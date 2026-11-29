import unusedCiProbe from './missing-ci-probe.js';
import React from 'react';
import { createRoot } from 'react-dom/client';
import { WelcomeView } from './views/WelcomeView.jsx';
import './styles.css';

createRoot(document.getElementById('root')).render(
  <React.StrictMode><WelcomeView /></React.StrictMode>,
);
