"""Isolated synthetic MQTT 5 acceptance using the MS-10 signal relay."""
from datetime import datetime, timezone
import json
from pathlib import Path
import re
import shutil
import subprocess
import tempfile
import time
import uuid

IMAGE = "eclipse-mosquitto:2.0.22@sha256:81a6193ae693942a3231cd3ac52875b02b7e3a19da671b2fb4b55cc874c5b279"
TOPIC = "uio/local/ms-10/operational/v1"


def mqtt(env, tls, distribution):
    def run(*cmd, **kwargs):
        return subprocess.run(cmd, check=True, timeout=45, capture_output=True, text=True, **kwargs).stdout

    with tempfile.TemporaryDirectory(prefix="ms10-broker-") as folder:
        path = Path(folder)
        for filename in ("ca.crt", "audit.crt", "audit.key", "signals.crt", "signals.key", "other.crt", "other.key"):
            shutil.copyfile(tls / filename, path / filename)
        (path / "broker.conf").write_text(
            "listener 8883 127.0.0.1\ncafile /tmp/test/ca.crt\ncertfile /tmp/test/audit.crt\n"
            "keyfile /tmp/test/audit.key\nrequire_certificate true\nuse_identity_as_username true\n"
            "allow_anonymous false\nacl_file /tmp/test/acl\nlog_type all\nlog_dest stdout\n", encoding="ascii")
        (path / "acl").write_text(f"user ms-10\ntopic write {TOPIC}\nuser n8n\ntopic read {TOPIC}\n", encoding="ascii")
        broker = run("docker", "run", "--rm", "-d", "--network", "none", "--entrypoint", "sh", IMAGE, "-c",
                     "until test -e /tmp/start; do sleep 0.1; done; chown -R mosquitto /tmp/test; "
                     "exec mosquitto -c /tmp/test/broker.conf").strip()
        if not re.fullmatch("[a-f0-9]{64}", broker):
            raise RuntimeError("Invalid disposable broker")
        subscriber = None
        try:
            run("docker", "cp", str(path), broker + ":/tmp/test")
            run("docker", "exec", broker, "touch", "/tmp/start")

            def client(exe, name):
                return ["docker", "exec", broker, exe, "-V", "mqttv5", "-h", "127.0.0.1", "-p", "8883",
                        "--cafile", "/tmp/test/ca.crt", "--cert", f"/tmp/test/{name}.crt",
                        "--key", f"/tmp/test/{name}.key", "-q", "1", "-t", TOPIC]

            for _ in range(20):
                if "running" in run("docker", "logs", broker):
                    break
                time.sleep(0.2)
            subscriber = subprocess.Popen([*client("mosquitto_sub", "signals"), "-C", "1", "-W", "30",
                                           "-F", "%q %r %t %p"], stdout=subprocess.PIPE, text=True)
            for _ in range(20):
                if "Sending SUBACK" in run("docker", "logs", broker):
                    break
                time.sleep(0.2)
            else:
                raise RuntimeError("MQTT subscription not acknowledged")
            subprocess.run([*client("mosquitto_pub", "other"), "-m", "denied"], capture_output=True, timeout=8)
            if "Denied PUBLISH" not in run("docker", "logs", broker):
                raise RuntimeError("Untrusted MQTT publisher was not explicitly blocked")
            packet = json.loads(run("java", "-cp", str(distribution / "lib/*"), "ec.uio.audit.runtime.SignalRelay",
                                    env=env).splitlines()[-1])
            payload = packet["payload"]
            uuid.UUID(payload["eventId"])
            if (packet["qos"] != 1 or packet["retained"] or packet["topic"] != TOPIC
                    or set(payload) != {"eventId", "status", "occurredAt"} or payload["status"] != "HEALTHY"):
                raise RuntimeError("Unexpected operational signal")
            for attempt in range(2):
                elapsed = (datetime.now(timezone.utc) - datetime.fromisoformat(payload["occurredAt"])).total_seconds()
                ttl = int(packet["remainingSeconds"] - elapsed)
                if elapsed < 0 or ttl < 1:
                    raise RuntimeError("Expired operational signal")
                try:
                    run(*client("mosquitto_pub", "audit"), "-m", json.dumps(payload),
                        "-D", "publish", "message-expiry-interval", str(ttl))
                    break
                except subprocess.CalledProcessError:
                    if attempt:
                        raise
            received, _ = subscriber.communicate(timeout=10)
            qos, retained, topic, data = received.strip().split(" ", 3)
            if (qos, retained, topic, json.loads(data)) != ("1", "0", TOPIC, payload):
                raise RuntimeError("Unexpected MQTT delivery")
            print("PASS MQTT 5 over mTLS, denied publisher, exact topic, QoS 1 and minimal payload")
        finally:
            run("docker", "stop", "-t", "2", broker)
            if subscriber is not None:
                subscriber.wait(timeout=5)
