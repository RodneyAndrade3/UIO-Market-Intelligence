#!/bin/sh
# Offline HTTP contract against a running fixture. Never include real callback data.
set -eu
origin=http://${QA_WEB_BIND_IP:-127.0.0.1}:8088

check() {
    status=$(curl --noproxy '*' -sS --path-as-is -o /dev/null -w '%{http_code}' --max-time 5 "$origin$2")
    if [ "$status" != "$1" ]; then
        echo "Expected $1 for $2, received $status" >&2
        exit 1
    fi
}

for route in / /index.html /access/invite /access/confirmed '/access/callback?code=synthetic' /_qa_web_health; do
    check 200 "$route"
done
for route in /api /api/ /api/../index.html /api/accounts /access/ /unknown /.env /manifest.json /assets/ /ocr/ /assets/not-present.js /assets/file.map; do
    check 404 "$route"
done
curl --noproxy '*' --max-time 5 -fsSI "$origin/access/invite" | grep -iq '^Referrer-Policy: no-referrer'
test "$(curl --noproxy '*' --max-time 5 -sS -X POST -o /dev/null -w '%{http_code}' "$origin/")" = 405
