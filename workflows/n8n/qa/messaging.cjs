'use strict';

// The pinned native RabbitMQ node sends client certificates only with SASL EXTERNAL.
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const tls = require('node:tls');
const crypto = require('node:crypto');
const {spawn, spawnSync} = require('node:child_process');
const ID = 'uioQaRabbitMq';
const secretNames = ['UIO_N8N_RABBITMQ_CA', 'UIO_N8N_RABBITMQ_CLIENT_CERT',
  'UIO_N8N_RABBITMQ_CLIENT_KEY', 'UIO_N8N_RABBITMQ_KEY_PASSPHRASE'];

function required(env, name) {
  if (typeof env[name] !== 'string' || !env[name].trim()) throw new Error(`Missing QA setting: ${name}`);
  return env[name];
}
function credential(env) {
  if (env.UIO_ENVIRONMENT !== 'qa' || env.UIO_N8N_MESSAGING_PROFILE !== 'mtls-external'
      || (env.NODE_TLS_REJECT_UNAUTHORIZED !== undefined && env.NODE_TLS_REJECT_UNAUTHORIZED !== '1')) {
    throw new Error('Invalid QA messaging profile or server verification');
  }
  const hostname = required(env, 'UIO_N8N_RABBITMQ_HOST');
  if (!/^[a-z0-9-]+[a-z0-9.-]*\.qa\.internal$/.test(hostname)
      || env.UIO_N8N_RABBITMQ_PORT !== '5671' || env.UIO_N8N_RABBITMQ_VHOST !== 'uio-qa') {
    throw new Error('Invalid private QA AMQPS endpoint');
  }
  const [ca, cert, key, passphrase] = secretNames.map(name => required(env, name));
  try {
    const certificate = new crypto.X509Certificate(cert);
    const authority = new crypto.X509Certificate(ca);
    const identity = crypto.createPrivateKey({key, passphrase});
    const now = Date.now();
    if (!authority.ca || !certificate.subject.split('\n').includes('CN=uio-qa-n8n')
        || now < Date.parse(authority.validFrom) || now >= Date.parse(authority.validTo)
        || now < Date.parse(certificate.validFrom) || now >= Date.parse(certificate.validTo)
        || !certificate.checkPrivateKey(identity) || !certificate.keyUsage?.includes('1.3.6.1.5.5.7.3.2')) {
      throw new Error('Rejected identity');
    }
    tls.createSecureContext({ca, cert, key, passphrase, minVersion: 'TLSv1.2'});
  } catch {
    // Never include PEM, passwords or library exception details in startup output.
    throw new Error('Invalid QA RabbitMQ trust or client identity');
  }
  return {id: ID, name: 'UIO QA RabbitMQ', type: 'rabbitmq',
    data: {hostname, port: 5671, vhost: 'uio-qa', ssl: true, passwordless: true,
      ca, cert, key, passphrase, username: '', password: ''}};
}
function bindWorkflow(workflow) {
  const result = structuredClone(workflow);
  const nodes = result.nodes.filter(node => node.type === 'n8n-nodes-base.rabbitmqTrigger');
  if (nodes.length !== 1 || result.active !== false
      || nodes[0].parameters.options.acknowledge !== 'executionFinishesSuccessfully'
      || nodes[0].parameters.options.assertQueue !== false) throw new Error('Invalid QA workflow acknowledgement contract');
  nodes[0].credentials = {rabbitmq: {id: ID, name: 'UIO QA RabbitMQ'}};
  return result;
}
function importCredential(env) {
  const value = credential(env);
  const folder = fs.mkdtempSync(path.join(os.tmpdir(), 'uio-qa-credential-'));
  fs.chmodSync(folder, 0o700);
  try {
    const file = path.join(folder, 'credentials.json');
    fs.writeFileSync(file, JSON.stringify([value]), {mode: 0o600});
    const imported = spawnSync('n8n', ['import:credentials', `--input=${file}`], {env, stdio: 'ignore'});
    if (imported.error || imported.status !== 0) throw new Error('QA credential import failed');
  } finally { fs.rmSync(folder, {recursive: true, force: true}); }
}
function prepareWorkflow(env) {
  const folder = fs.mkdtempSync(path.join(os.tmpdir(), 'uio-qa-workflow-'));
  fs.chmodSync(folder, 0o700);
  try {
    const workflow = bindWorkflow(JSON.parse(fs.readFileSync(path.join(__dirname, 'study-registration.v1.json'), 'utf8')));
    if (workflow.id !== 'uioStudyNotificationV1') throw new Error('Unexpected QA workflow ID');
    const file = path.join(folder, 'workflow.json');
    fs.writeFileSync(file, JSON.stringify(workflow), {mode: 0o600});
    const steps = [['import:workflow', '--input=' + file], ['publish:workflow', '--id=' + workflow.id]];
    for (const step of steps) {
      const result = spawnSync('n8n', step, {env, stdio: 'ignore'});
      if (result.error || result.status !== 0) throw new Error('QA workflow preparation failed');
    }
    console.log('QA workflow prepared');
  } finally { fs.rmSync(folder, {recursive: true, force: true}); }
}
function main(args, env) {
  if (args[0] === 'render-workflow') {
    if (args.length !== 2) throw new Error('Specify the private output file');
    const workflow = JSON.parse(fs.readFileSync(path.join(__dirname, 'study-registration.v1.json'), 'utf8'));
    fs.writeFileSync(args[1], JSON.stringify(bindWorkflow(workflow)), {mode: 0o600, flag: 'wx'});
    return;
  }
  importCredential(env);
  const runtime = {...env, NODE_TLS_REJECT_UNAUTHORIZED: '1'};
  for (const name of secretNames) delete runtime[name];
  // Credentials are now in the encrypted n8n DB, not workflow-accessible environment expressions.
  if (args.length === 1 && args[0] === 'prepare-workflow') {
    prepareWorkflow(runtime);
    return;
  }
  const child = spawn('/docker-entrypoint.sh', args, {env: runtime, stdio: 'inherit'});
  for (const signal of ['SIGINT', 'SIGTERM']) process.on(signal, () => child.kill(signal));
  child.on('error', () => { console.error('QA n8n startup failed'); process.exitCode = 1; });
  child.on('exit', code => { process.exitCode = code ?? 1; });
}
if (require.main === module) {
  try { main(process.argv.slice(2), process.env); }
  catch (error) { console.error(error.message); process.exitCode = 1; }
}
module.exports = {credential, bindWorkflow, secretNames};
