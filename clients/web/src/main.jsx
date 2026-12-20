import React from 'react';
import { createRoot } from 'react-dom/client';
import { AccessView, ConfigurationView } from './views/AccessView.jsx';
import { createConfiguredClient } from './models/supabaseClient.js';
import { createAuthModel } from './models/authModel.js';
import { resolveNativeAccountEndpoint } from './models/accountEndpoint.js';
import { createInvitationModel, readInvitation } from './models/invitationModel.js';
import { InvitationView } from './views/InvitationView.jsx';
import { createOAuthModel, initializeOAuth, readOAuthCallback } from './models/oauthModel.js';
import './styles.css';

const native = import.meta.env.MODE === 'native';
// Native shells will handle redirects through their external browser adapters.
let callback = native ? null : readOAuthCallback();
let invitation = native || callback ? null : readInvitation();
let client;
let accountEndpoint;
try {
  accountEndpoint = native ? resolveNativeAccountEndpoint(import.meta.env.VITE_API_ORIGIN) : undefined;
  client = createConfiguredClient();
} catch { client = null; }
const initialization = client ? initializeOAuth(client.auth, callback) : null;
callback = null;
const model = client ? createAuthModel(client.auth, fetch, globalThis, { initialization, accountEndpoint }) : null;
const oauth = client && !native ? createOAuthModel(client.auth, {
  url: import.meta.env.VITE_SUPABASE_URL, key: import.meta.env.VITE_SUPABASE_PUBLISHABLE_KEY,
}) : null;
const invitationModel = client && invitation ? createInvitationModel(client.auth, invitation) : null;
invitation = null;
createRoot(document.getElementById('root')).render(
  <React.StrictMode>{invitationModel ? <InvitationView model={invitationModel} />
    : model ? <AccessView model={model} oauth={oauth} /> : <ConfigurationView />}</React.StrictMode>,
);
