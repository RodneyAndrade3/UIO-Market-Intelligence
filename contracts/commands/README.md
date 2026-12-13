# RabbitMQ work schemas

[NotifyStudyRegistered v1](studies/v1/NotifyStudyRegistered.schema.json) is
addressed only to `n8n.study-registration.v1` (SCRUM-24). MS-02 derives one logical
command per `(environment, eventId)`. `commandId` is Java
`UUID.nameUUIDFromBytes(UTF-8("NotifyStudyRegistered:v1:" + environment + ":" + eventId))`.
The full body, including original event/correlation/time values, is persisted
before dispatch. Only study and owner UUIDs are projected; there is no recipient
address, business text, survey data or provider credential in the command.

The durable direct exchange is `uio.<environment>.work.v1`; the routing key is
`n8n.study-registration.v1`; the durable quorum queue is
`uio.<environment>.n8n.study-registration.v1`. Messages use delivery mode 2,
JSON content type, `message_id=commandId`, the original correlation UUID and
environment/schema/event headers. Publisher confirms plus mandatory routing are
required. `dispatched_at` means broker acceptance into a routed queue, not n8n
execution or notification success. Nacks, returns, timeouts and disconnections
never establish successful dispatch.

SCRUM-24 must atomically persist a unique `(environment, commandId)` receipt and
one logical execution/outcome before acknowledging RabbitMQ. Repeated IDs must
have the same body and event identity; conflicts require quarantine. Preserve
IDs through retries and callbacks. An external notification provider also needs
a supported idempotency key or reconciliation for uncertain sends. No exactly
once physical delivery or external notification is claimed by SCRUM-23.

The work queue has a delivery limit of five and at least once dead-lettering to
the durable direct exchange `uio.<environment>.work.v1.failed`, routing key
`study-registration.failed`, and quorum queue with `.failed` appended to the work
queue name. SCRUM-24 must use manual acknowledgements and bounded processing;
an operator repairs the cause and republishes the original body/properties with
confirms and mandatory routing. It must never generate a replacement command ID
to bypass deduplication. MS-02 publisher failures remain in its SQL FAILED state,
independent of the consumer dead-letter queue. See the
[SQL recovery procedure](../../services/studies/README.md#delivery-and-recovery).

## Notification outcome and callback

[NotificationOutcome v1](studies/v1/NotificationOutcome.schema.json) carries the
original environment, command, event and correlation identifiers, the first
logical n8n execution ID, a stable controlled-destination notification UUID and
the completion timestamp. `NOTIFIED` means the local destination committed its
record. It does not mean MS-01 or MS-02 received the callback. `FAILED` is a
terminal reviewed result; exhausted or uncertain transport attempts alone do
not invent a failed notification result.

MS-01 accepts `POST /api/v1/notification-outcomes` as UTF-8 JSON, at most 8192
bytes. This route uses HMAC independently of end-user bearer authentication.
`UIO_NOTIFICATION_CALLBACK_SECRET` must contain at least 32 characters and be
configured outside the repository. An absent secret disables this route.
`X-UIO-Signature` is lowercase hex HMAC-SHA256 over the following prefix followed
immediately by the **original request bytes**, without JSON reserialization:

```text
v1\nPOST\n/api/v1/notification-outcomes\n<environment>\n<X-UIO-Timestamp>\n<X-UIO-Nonce>\n<body bytes>
```

Timestamp is Unix seconds; MS-01 accepts at most 300 seconds old or 30 seconds
ahead. Nonce is a canonical UUID. Environment is the receiver's configured
`UIO_ENVIRONMENT` and must also match the signed body. Comparison uses
`MessageDigest.isEqual`. MS-01 commits the unique `(environment, nonce)` before
forwarding. A reused nonce returns 409, including after a lost HTTP response.
Retry with a fresh timestamp/nonce/signature and the **identical outcome**.
Invalid signatures or stale requests return 401, invalid bodies return 400,
logical conflicts return 409 and transient forwarding failures return 503.

The private `Studies.RecordNotificationOutcome` RPC uses the existing mTLS
contract and MS-01 SPIFFE identity enforcement. MS-02 validates the configured
environment and the original command/event/correlation relationship, locks the
command and commits one outcome per `(environment, commandId)`. Identical
outcomes return the stored result; contradictory outcomes are rejected and
recorded in `notification_outcome_conflict`. No adapter may query MS-02's
database directly. The automation adapter owns a separate infrastructure store.

See [workflow configuration and recovery](../../workflows/n8n/README.md).
No paid call or survey publication is activated here.
