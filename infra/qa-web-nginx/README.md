# QA static origin

## Stage a private release

This option is off by default. Review the [private bucket](../terraform/qa/web-nginx/README.md)
and the [ALB settings](../terraform/qa/runtime-ec2/README.md#optional-qa-web-listener) separately.
Reuse the approved QA web workflow and its exact passing Service CI artifact.
Set `UIO_QA_WEB_ORIGIN=nginx` only for this option. The protected QA environment,
approved commit, browser configuration and manual dispatch checks still apply.
Run `verify` first. After approval, `stage-nginx` writes only the private archive
and manifest. It never restarts MS-01 or switches the active site. The default
CloudFront path has its own `publish` operation.

Preserve the successful staging receipt with the approved SHA. Download
`bundle.tar.gz` and `manifest.json` from the exact prefix and version IDs in the
receipt using the trusted QA operator session. Require the expected bucket
owner on both reads. Transfer both files through the approved private operator
channel. Do not copy AWS credentials into the container. Compare the manifest
digest to the receipt from Actions, independently of the downloaded objects.
Repeat staging with the same build to recover interrupted uploads. Existing
objects must match their checksums. Keep previous versions for rollback.

The HTTPS ALB forwards web requests over private HTTP to MS-01 port 8088. Restrict ingress to the ALB security group and bind the service to the private interface. Nginx serves the four browser routes and an allowlist of public build files. It rejects API requests, disables access logging and discards request errors to keep tokens, query strings, cookies and headers out of logs. The health probe checks for the active index and returns 200 or 503.

## Prepare the Linux host

Use Python 3.9+ and a local filesystem supporting flock, relative symlinks and atomic rename. Provision /srv/qa-web with mode 0755, owned by a single trusted release operator. Only that operator should have write access. Keep downloaded artifacts outside the mount. Pass the manifest SHA-256 from the independently approved publisher receipt. The host tool needs only activate.py and the two local files downloaded from the recorded private S3 object versions. It has no AWS client or credentials.

Run from this directory. Set QA_WEB_BIND_IP to the host's private IPv4 address and MANIFEST_SHA to the approved lowercase digest. Save the active digest from readlink before switching.

```sh
export QA_WEB_ROOT=/srv/qa-web
readlink "$QA_WEB_ROOT/current"  # releases/<previous digest>/dist, absent on first install
python3 activate.py --root "$QA_WEB_ROOT" activate manifest.json bundle.tar.gz --sha256 "$MANIFEST_SHA"
docker compose config --quiet
docker compose up -d --wait
sh check.sh
```

Mount the entire release root so each atomic link replacement is visible without restarting Nginx. The container runs as UID 101 with a read-only filesystem. It receives only public files, local release metadata and its static configuration. The publisher checks build content for possible credentials. The host verifies manifest, compressed bundle, all member names, file types, sizes and individual SHA-256 values before switching. Each digest identifies a retained release. An existing release must pass verification again. A failed check leaves the active link in place.

## Roll back

Set PREVIOUS_SHA from the saved link or approved receipt. Rollback rechecks the retained manifest and files, then replaces the link under the same lock. Keep both releases available until verification is complete.

```sh
python3 activate.py --root "$QA_WEB_ROOT" rollback --sha256 "$PREVIOUS_SHA"
sh check.sh
```

## Offline checks

Run `bash infra/qa-web-nginx/smoke.sh` with Linux Docker and curl to test the
Compose service on loopback using temporary static files. The check removes
its own container and test directory on exit.

Run `python3 -B infra/qa-web-nginx/test_activate.py -v` from the repository root. The atomic switch test requires Linux. For HTTP checks use a disposable Linux directory (mode 0755), a synthetic package from scripts/qa_web_stage.py and QA_WEB_BIND_IP=127.0.0.1. Set QA_WEB_ROOT to that absolute directory, run the activation and Compose commands above, then run `docker compose down` on the fixture. The HTTP checks require curl and use synthetic callback data.
