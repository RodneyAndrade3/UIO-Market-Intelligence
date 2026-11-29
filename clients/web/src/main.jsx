import React from 'react';
import { createRoot } from 'react-dom/client';
import { AccessView, ConfigurationView } from './views/AccessView.jsx';
import { createConfiguredClient } from './models/supabaseClient.js';
import { createAuthModel } from './models/authModel.js';
import './styles.css';

let client;
try { client = createConfiguredClient(); } catch { client = null; }
const model = client ? createAuthModel(client.auth) : null;
createRoot(document.getElementById('root')).render(
  <React.StrictMode>{model ? <AccessView model={model} /> : <ConfigurationView />}</React.StrictMode>,
);
