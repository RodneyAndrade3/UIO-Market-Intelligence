// Isolated synthetic provider. Only the disposable acceptance runner starts this server.
const http = require('node:http');
const crypto = require('node:crypto');
const users = JSON.parse(process.env.SYNTHETIC_USERS);
const { privateKey, publicKey } = crypto.generateKeyPairSync('rsa', { modulusLength: 2048 });
const jwk = { ...publicKey.export({ format: 'jwk' }), kid: 'foundation-synthetic', alg: 'RS256', use: 'sig' };
const issuer = 'https://foundation.synthetic.invalid/auth/v1';
function token(user) {
  const now = Math.floor(Date.now() / 1000);
  const enc = value => Buffer.from(JSON.stringify(value)).toString('base64url');
  const body = `${enc({ alg: 'RS256', kid: jwk.kid, typ: 'JWT' })}.${enc({
    iss: issuer, sub: user.subject, aud: 'authenticated', role: 'authenticated',
    iat: now, exp: now + 900, is_anonymous: false,
  })}`;
  return `${body}.${crypto.sign('RSA-SHA256', Buffer.from(body), privateKey).toString('base64url')}`;
}
function identify(bearer) {
  try {
    const [head, body, signature] = bearer.replace(/^Bearer /, '').split('.');
    if (!crypto.verify('RSA-SHA256', Buffer.from(`${head}.${body}`), publicKey, Buffer.from(signature, 'base64url'))) return null;
    const claims = JSON.parse(Buffer.from(body, 'base64url'));
    return claims.exp > Date.now() / 1000 && claims.iss === issuer
      ? users.find(user => user.subject === claims.sub) : null;
  } catch { return null; }
}
http.createServer(async (req, res) => {
  res.setHeader('Access-Control-Allow-Origin', process.env.SYNTHETIC_WEB_ORIGIN);
  res.setHeader('Access-Control-Allow-Headers', 'authorization,apikey,content-type,x-client-info,x-supabase-api-version');
  res.setHeader('Access-Control-Allow-Methods', 'GET,POST,OPTIONS');
  res.setHeader('Cache-Control', 'no-store');
  const send = (status, value) => { res.writeHead(status, { 'Content-Type': 'application/json' }); res.end(JSON.stringify(value)); };
  if (req.method === 'OPTIONS') return send(200, {});
  const path = new URL(req.url, 'http://localhost').pathname;
  if (path === '/auth/v1/.well-known/jwks.json') return send(200, { keys: [jwk] });
  if (path === '/auth/v1/settings') return send(200, { external: { email: true } });
  if (path === '/auth/v1/user') {
    const user = identify(req.headers.authorization || '');
    return send(user ? 200 : 401, user ? {
      id: user.subject, aud: 'authenticated', email: user.email,
      identities: [{ provider: 'email', identity_id: user.identity }],
    } : { message: 'Invalid synthetic session' });
  }
  if (path === '/auth/v1/logout') return send(200, {});
  if (path === '/auth/v1/token' && req.method === 'POST') {
    let raw = '';
    for await (const chunk of req) { raw += chunk; if (raw.length > 4096) { res.destroy(); return; } }
    let input;
    try { input = JSON.parse(raw); } catch { return send(400, {}); }
    const user = users.find(value => value.email === input.email && input.password === process.env.SYNTHETIC_PASSWORD);
    return send(user ? 200 : 400, user ? {
      access_token: token(user), token_type: 'bearer', expires_in: 900,
      refresh_token: 'synthetic-refresh-unused',
      user: { id: user.subject, aud: 'authenticated', email: user.email, app_metadata: { provider: 'email' }, user_metadata: {} },
    } : { error_code: 'invalid_credentials', message: 'Invalid synthetic credentials' });
  }
  send(404, {});
}).listen(9000, '0.0.0.0');
