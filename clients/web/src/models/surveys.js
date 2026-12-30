const capability = /^[a-zA-Z0-9_-]{43}$/;

export function shareOrigin(env = import.meta.env, location = globalThis.location) {
  const native = env.MODE === 'native';
  try {
    const origin = new URL(native ? env.VITE_SURVEY_WEB_ORIGIN || env.VITE_REGISTRATION_WEB_ORIGIN : location.origin);
    const development = !native && origin.protocol === 'http:' && ['localhost', '127.0.0.1'].includes(origin.hostname);
    if (origin.href === origin.origin + '/' && (development || origin.protocol === 'https:')) return origin.origin;
  } catch { /* Without a web origin a native client cannot produce a shareable link. */ }
  return null;
}

export function publicLink(origin, token) {
  if (!origin || !capability.test(token)) throw new Error('No se recibió un enlace válido. Actualiza el estado.');
  return origin + '/#/survey/' + token;
}

export function publicSurvey(fragment, request = fetch) {
  const token = /^#\/survey\/([a-zA-Z0-9_-]{43})$/.exec(fragment)?.[1];
  const unavailable = 'Esta encuesta no está disponible. Comprueba el enlace o consulta con quien te invitó.';
  async function post(action, submission) {
    if (!token) throw new Error(unavailable);
    const options = {
      method: 'POST', credentials: 'omit', cache: 'no-store', redirect: 'error', referrerPolicy: 'no-referrer',
      headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ token, submission }),
      signal: AbortSignal.timeout(20000),
    };
    let response;
    try {
      response = await request('/api/v1/public/surveys/' + action, options);
    } catch {
      throw new Error('Se perdió la conexión. Vuelve a intentarlo.');
    }
    if (!response.ok) throw Object.assign(new Error({
      400: 'Revisa las respuestas y la versión del formulario.',
      404: unavailable,
      413: 'El envío supera el tamaño permitido.',
      409: 'No se pudo registrar la respuesta. La encuesta pudo cerrarse o completar su cupo.',
      429: 'Demasiados intentos. Espera un momento antes de reintentar.',
    }[response.status] || 'El servicio no está disponible. Reintenta en unos minutos.'), { status: response.status });
    try { return await response.json(); }
    catch { throw new Error('No se recibió una respuesta válida. Vuelve a intentarlo.'); }
  }
  return {
    async form() {
      const data = await post('form');
      if (data?.noticeVersion !== 'v1' || !Number.isInteger(data.version) || data.version < 1 ||
          !Array.isArray(data.prompts) || !data.prompts.length || data.prompts.length > 20 ||
          data.prompts.some(p => !['TEXT', 'SINGLE_CHOICE', 'MULTIPLE_CHOICE'].includes(p.type) ||
            !Array.isArray(p.options) || typeof p.mandatory !== 'boolean')) throw new Error(unavailable);
      return data;
    },
    async submit(submission) {
      if (submission?.accepted !== true || submission.noticeVersion !== 'v1') {
        throw new Error('Necesitas aceptar el aviso de participación.');
      }
      return post('responses', submission);
    },
  };
}

export function submissionFor(form, data) {
  const answers = form.prompts.flatMap(({ mandatory, type, options }, index) => {
    const position = index + 1;
    const values = data.getAll('answer-' + position).map(text => text.trim()).filter(Boolean);
    if (!values.length && mandatory) throw new Error('Responde la pregunta ' + position + '.');
    if (values.length > 1 && type !== 'MULTIPLE_CHOICE' || new Set(values).size !== values.length ||
        (type !== 'TEXT' && values.some(v => !options.includes(v)))) throw new Error('Revisa la pregunta ' + position + '.');
    return values.length ? [{ position, values }] : [];
  });
  if (!answers.length) throw new Error('Responde al menos una pregunta.');
  if (!data.has('consent')) throw new Error('Necesitas aceptar el aviso de participación.');
  return { requestId: crypto.randomUUID(), version: form.version, noticeVersion: form.noticeVersion, accepted: true, answers };
}

export function surveyContent(form, questions) {
  const field = name => form.get(name)?.trim();
  const title = field('title');
  if (!title) throw new Error('Escribe el título de la encuesta.');
  const audience = field('audience');
  const method = field('method');
  const samplingRationale = field('samplingRationale') || null;
  const responseTarget = field('responseTarget') ? Number(field('responseTarget')) : null;
  const recruitment = audience || method || samplingRationale || responseTarget !== null
    ? { audience, method, responseTarget, samplingRationale } : null;
  if (recruitment && !(audience && method)) throw new Error('Completa el público y el método de convocatoria.');
  if (responseTarget !== null && !(Number.isInteger(responseTarget) && responseTarget >= 1 &&
    responseTarget <= 500 && samplingRationale)) throw new Error('Indica una meta entre 1 y 500 y justifica la muestra.');
  if (questions.length > 20) throw new Error('Se admiten hasta 20 preguntas.');
  const items = questions.map(({ key, type }, i) => {
    const prompt = field('prompt-' + key);
    const purpose = field('purpose-' + key);
    const rationale = field('rationale-' + key);
    if (!prompt || !purpose || !rationale) throw new Error('Completa y justifica la pregunta ' + (i + 1) + '.');
    const options = type === 'TEXT' ? [] : field('options-' + key).split('\n').map(s => s.trim()).filter(Boolean);
    if (type !== 'TEXT' && (options.length < 2 || new Set(options).size !== options.length)) {
      throw new Error('Añade al menos dos opciones distintas a la pregunta ' + (i + 1) + '.');
    }
    return { prompt, purpose, rationale, type, options, mandatory: form.has('mandatory-' + key) };
  });
  return { title, recruitment, questions: items };
}
