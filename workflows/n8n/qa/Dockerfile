# Build locally for review; publication and QA activation require separate authorization.
FROM ghcr.io/n8n-io/n8n:2.49.8@sha256:9a83f64039070a846723cdf7d95b85db9ad1e6fadb38cad1ca12eceb04e04f33
COPY --chown=node:node workflows/n8n/qa/messaging.cjs /opt/uio/qa/messaging.cjs
COPY --chown=node:node workflows/n8n/study-registration.v1.json /opt/uio/qa/study-registration.v1.json
ENTRYPOINT ["tini", "--", "node", "/opt/uio/qa/messaging.cjs"]
CMD ["start"]
