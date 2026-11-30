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

No n8n workflow, callback, paid call or survey publication is activated here.
