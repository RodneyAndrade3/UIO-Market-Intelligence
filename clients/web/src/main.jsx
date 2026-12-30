import React from 'react';
import { createRoot } from 'react-dom/client';
import { AccessView, ConfigurationView } from './views/AccessView.jsx';
import { createConfiguredClient } from './models/supabaseClient.js';
import { createAuthModel } from './models/authModel.js';
import { resolveNativeAccountEndpoint } from './models/accountEndpoint.js';
import { createInvitationModel, readInvitation } from './models/invitationModel.js';
import { InvitationView } from './views/InvitationView.jsx';
import { createOAuthModel, initializeOAuth, readOAuthCallback } from './models/oauthModel.js';
import { createRegistration, emailCallback, readEmailReturn } from './models/emailRegistration.js';
import { nativeBridge, createNativeFlow } from './models/nativeOAuth.js';
import './styles.css';

const native = import.meta.env.MODE === 'native';
const survey = !native && location.pathname === '/' && location.hash.startsWith('#/survey/');
if (survey) {
  const fragment = location.hash;
  history.replaceState(null, '', '/');
  const PublicSurvey = React.lazy(() => import('./views/PublicSurvey.jsx'));
  createRoot(document.getElementById('root')).render(
    <React.Suspense fallback={<p role="status">Abriendo encuesta…</p>}>
      <PublicSurvey fragment={fragment} />
    </React.Suspense>);
} else {
  startAccount();
}

function startAccount() {
  const bridge = native ? nativeBridge(import.meta.env) : null;
  const emailNotice = native ? '' : readEmailReturn();
  const redirect = emailCallback(import.meta.env, native);
  let callback = native || emailNotice ? null : readOAuthCallback();
  let invitation = native || callback ? null : readInvitation();
  let client;
  let accountEndpoint;
  try {
    accountEndpoint = native ? resolveNativeAccountEndpoint(import.meta.env.VITE_API_ORIGIN) : undefined;
    client = createConfiguredClient();
  } catch { client = null; }
  const nativeFlow = client && bridge ? createNativeFlow(client.auth, bridge) : null;
  const microsoftEnrollment = import.meta.env.VITE_MICROSOFT_ENROLLMENT === 'true';
  const googleEnrollment = import.meta.env.VITE_GOOGLE_ENROLLMENT === 'true';
  const initialization = client ? initializeOAuth(client.auth, callback, client.attempt) : null;
  callback = null;
  const register = client && createRegistration(client.auth, redirect);
  const model = client ? createAuthModel(client.auth, fetch, globalThis, {
    initialization, nativeFlow, accountEndpoint, googleEnrollment, microsoftEnrollment, emailEnrollment: Boolean(register), emailNotice,
  }) : null;
  const oauth = client && (!native || nativeFlow) ? createOAuthModel(client.auth, {
    nativeAvailable: bridge?.available,
    nativeLogin: nativeFlow ? model.signInNative : undefined,
    cancel: nativeFlow?.cancel,
    attempt: googleEnrollment || microsoftEnrollment ? client.attempt : undefined,
    url: import.meta.env.VITE_SUPABASE_URL, key: import.meta.env.VITE_SUPABASE_PUBLISHABLE_KEY,
  }) : null;
  const invitationModel = client && invitation ? createInvitationModel(client.auth, invitation) : null;
  invitation = null;
  createRoot(document.getElementById('root')).render(
    <React.StrictMode>{invitationModel ? <InvitationView model={invitationModel} />
      : model ? <AccessView model={model} oauth={oauth} registrationEnabled={Boolean(register)} register={register} /> : <ConfigurationView />}</React.StrictMode>,
  );
}
