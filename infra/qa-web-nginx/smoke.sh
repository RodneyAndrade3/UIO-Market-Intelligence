#!/usr/bin/env bash
# Linux-only loopback fixture. Never mount a real release or contact AWS.
set -euo pipefail
cd "$(dirname "$0")"
export QA_WEB_BIND_IP=127.0.0.1
QA_WEB_ROOT=$(mktemp -d)
export QA_WEB_ROOT
project="qa-web-check-$$"
cleanup() {
  docker compose -p "$project" down --timeout 3
  rm -rf -- "$QA_WEB_ROOT"
}
trap cleanup EXIT
chmod 755 "$QA_WEB_ROOT"
mkdir -p "$QA_WEB_ROOT/current/assets" "$QA_WEB_ROOT/current/ocr"
echo '<h1>QA fixture</h1>' > "$QA_WEB_ROOT/current/index.html"
echo 'export default 1' > "$QA_WEB_ROOT/current/assets/test.js"
echo '/* fixture */' > "$QA_WEB_ROOT/current/ocr/worker.min.js"
docker compose -p "$project" up -d --wait --wait-timeout 75
sh check.sh
curl -fsS --max-time 5 --noproxy '*' http://127.0.0.1:8088/access/callback | cmp "$QA_WEB_ROOT/current/index.html" -
curl -fsS --max-time 5 --noproxy '*' http://127.0.0.1:8088/assets/test.js | cmp "$QA_WEB_ROOT/current/assets/test.js" -
curl -fsS --max-time 5 --noproxy '*' http://127.0.0.1:8088/ocr/worker.min.js | cmp "$QA_WEB_ROOT/current/ocr/worker.min.js" -
