import React from 'react';
import { createRoot } from 'react-dom/client';
import { AccessView, ConfigurationView } from './views/AccessView.jsx';
import { createConfiguredClient } from './models/supabaseClient.js';
import { createAuthModel } from './models/authModel.js';
import { createInvitationModel, readInvitation } from './models/invitationModel.js';
import { InvitationView } from './views/InvitationView.jsx';
import './styles.css';

let invitation = readInvitation();
let client;
try { client = createConfiguredClient(); } catch { client = null; }
const model = client ? createAuthModel(client.auth) : null;
const invitationModel = client && invitation ? createInvitationModel(client.auth, invitation) : null;
invitation = null;
createRoot(document.getElementById('root')).render(
  <React.StrictMode>{invitationModel ? <InvitationView model={invitationModel} />
    : model ? <AccessView model={model} /> : <ConfigurationView />}</React.StrictMode>,
);
