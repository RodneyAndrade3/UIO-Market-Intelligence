// Executed only inside the pinned n8n image on the isolated synthetic network.
const fs = require('node:fs');
const amqp = require('node:module').createRequire(fs.realpathSync('/usr/local/lib/node_modules/n8n/node_modules/n8n-nodes-base/dist/nodes/RabbitMQ/GenericFunctions.js'))('amqplib');
const mode = process.argv[2];
const queue = 'uio.qa.n8n.study-registration.v1';
const exchange = 'uio.qa.work.v1';
const owner = process.env.PROBE_OWNER || 'studies';
const timer = setTimeout(() => { console.error('PROBE_TIMEOUT'); process.exit(2); }, 20000);
async function run() {
  if (mode === 'peer') {
    const target = process.env.PROBE_PEER || 'rabbitmq-0-0.rabbitmq-members.uio-qa-messaging.svc.cluster.local';
    await new Promise((resolve,reject) => {
      const options = {host:target, port:25672, servername:process.env.PROBE_HOST || target,
        ca:fs.readFileSync('/fixture/'+(process.env.PROBE_WRONG_CA ? 'wrong-ca.crt' : 'peer-ca.crt')), rejectUnauthorized:true};
      if (!process.env.PROBE_NO_CERT) {
        options.cert=fs.readFileSync('/fixture/rabbitmq-0-peer.crt');
        options.key=fs.readFileSync('/fixture/rabbitmq-0-peer.key');
      }
      const socket = require('node:tls').connect(options);
      socket.on('error',reject);
      socket.on('secureConnect',()=>{ setTimeout(()=>{socket.end();resolve();},250); });
    });
    return;
  }
  const tls = {ca: fs.readFileSync('/fixture/' + (process.env.PROBE_WRONG_CA ? 'wrong-ca.crt' : 'ca.crt')),
    rejectUnauthorized: true, servername: process.env.PROBE_HOST || 'rabbitmq.qa.internal'};
  if (!process.env.PROBE_NO_CERT) {
    tls.cert = fs.readFileSync('/fixture/' + owner + '.crt');
    tls.key = fs.readFileSync('/fixture/' + owner + '.key');
  }
  tls.credentials = owner === 'n8n' ? amqp.credentials.external() : amqp.credentials.plain('uio-qa-studies',process.env.PROBE_PASS);
  const connection = await amqp.connect({protocol:'amqps',hostname:tls.servername,port:5671,vhost:'uio-qa'}, tls);
  connection.on('error', () => {});
  try {
    const channel = await connection.createConfirmChannel();
    channel.on('error', () => {});
    if (mode === 'publish') {
      channel.publish(exchange, 'n8n.study-registration.v1', Buffer.from(process.argv[3]), {persistent:true,mandatory:true,messageId:process.argv[3]});
      await channel.waitForConfirms();
    } else if (mode === 'denied') {
      await channel.assertQueue('foreign-owner', {durable:true});
    } else if (mode === 'get' || mode === 'requeue' || mode === 'empty') {
      const msg = await channel.get(queue, {noAck:false});
      if (mode === 'empty') { if (msg) throw new Error('Unexpected duplicate'); }
      else {
        if (!msg || msg.content.toString() !== process.argv[3] || msg.properties.messageId !== process.argv[3]) throw new Error('Original ID lost');
        if (mode === 'requeue') channel.nack(msg,false,true); else channel.ack(msg);
      }
    }
    await channel.close();
  } finally { await connection.close(); }
}
run().then(() => {clearTimeout(timer);console.log('PROBE_OK');}).catch(() => {
  clearTimeout(timer);console.error('PROBE_REJECTED');process.exitCode=1;
});
