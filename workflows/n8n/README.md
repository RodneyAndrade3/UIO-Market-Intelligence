# n8n workflow exports

`study-registration.v1.json` is the sanitized RabbitMQ-triggered workflow for
the internal study registration notification. It contains no credentials or
recipient addresses. The destination is an authenticated local HTML inbox owned
by the automation adapter; it never sends email, surveys or messages to people.
The future MQTT path remains MS-10 operational telemetry only.

## Runtime and acknowledgement boundary

The repository pins n8n `2.49.8`. Its installed
`n8n-nodes-base/dist/nodes/RabbitMQ/GenericFunctions.js` calls `channel.ack` when
the execution response promise resolves without `resultData.error` in
`executionFinishesSuccessfully` mode. A failing execution calls `channel.nack`
with requeue; the quorum delivery limit bounds these redeliveries. The default
`immediately` mode is unsuitable. Completion of a node does not itself provide
durable deduplication, and the execution response promise is not an atomic
transaction with the application outcome.

The workflow therefore commits `/receive` in a small infrastructure adapter,
then calls `/notify`. The adapter is under `runtime/` because receipts, the
controlled test inbox and callback transport belong to automation infrastructure,
not an eleventh business microservice. It connects only to its own PostgreSQL
database. It imports neither application entities nor service SQL. MS-01 and
MS-02 retain their own databases and independently built artifacts.

`/receive` validates the canonical command schema, logical recipient, deterministic
command ID and broker identity properties. It commits a unique environment/command
receipt and execution attempt. Canonical JSON equality permits property-order
changes; changed content under an existing ID is rejected, with its hash recorded
in quarantine for review. `/notify` locks that receipt and atomically inserts one
visible notification, the fixed callback body and the NOTIFIED state. A successful
workflow can then acknowledge RabbitMQ even when the callback transport is down.
Concurrent physical n8n executions reuse the first logical execution/outcome.

Broker acceptance, persisted automation receipt, real n8n execution, local
notification and callback delivery to MS-02 are separate evidence. Never infer
the latter stages from `dispatched_at`, a successful trigger, or an HTTP timeout.
The local destination's unique key provides idempotency. An external destination
would require its own supported idempotency key or a reconciliation protocol;
this implementation makes no exactly-once external-effect guarantee.

## Isolated acceptance run

With Docker, Python 3.10+, Java 25 and OpenSSL:

```sh
python scripts/test_notifications.py
```

The runner builds both services with their strict checks, starts disposable
PostgreSQL/RabbitMQ/n8n instances, imports temporary credentials, publishes the
workflow and sends synthetic commands using real AMQP publisher confirms and
mandatory routing. The adapter uses a separate database role that cannot connect
to the application databases. Both verified service JARs run on Java 25 inside
the disposable Docker network. The callback crosses real HTTP to MS-01 and the
authenticated mTLS gRPC contract to MS-02. The runner extracts persisted n8n
execution IDs from the stopped runtime's SQLite database and removes that database
copy. No mocked node or workflow engine is used for the real-workflow cases.
The explicitly named component uncertainty case exercises the adapter protocol
directly and is not evidence of an n8n-triggered execution.

Synthetic HTML, command/outcome/execution evidence and JUnit are written to the
ignored `.local/notification-*/` directory. CI publishes only selected evidence
and redacted logs, never credential JSON, TLS files or the n8n database.

For another isolated runtime, build with
`docker build -f workflows/n8n/runtime/Dockerfile -t uio/notification-runtime:local .`.
Configure `AUTOMATION_DB_URL`, `AUTOMATION_TOKEN`, `UIO_ENVIRONMENT`,
`CALLBACK_URL` and `UIO_NOTIFICATION_CALLBACK_SECRET` outside the repository.
`AUTOMATION_TOKEN` and the callback secret need at least 32 characters. Set n8n's
`AUTOMATION_URL` and matching token/environment, permit environment expressions
with `N8N_BLOCK_ENV_ACCESS_IN_NODE=false`, and bind the trigger to a separately
configured RabbitMQ credential. Provision the exact queue topology from
`contracts/commands/` first; the trigger checks it with `assertQueue=false`.
Enable persisted successful and failed executions and import/publish the workflow.
The runner does this automatically and does not change the existing local Compose
stack, initialized volumes, real credentials or AWS resources.

## Retry and recovery

RabbitMQ failures requeue up to the contract's delivery limit, then dead-letter
the original message. After repairing the cause, republish the original body and
properties with mandatory routing and confirms. Preserve all identifiers. A
receipt left in RECEIVED is safe to resume this way. Malformed or conflicting
commands require review; never substitute a command ID to bypass quarantine.

The callback outbox claims rows with PostgreSQL locks and a fenced 15-second
lease. It retries transport/503 failures with bounded backoff, up to five attempts.
An expired lease resumes after process restart, preserving the original outcome.
401/400/409 or exhausted attempts become FAILED for operator review; this is the
**callback transport state**, not a replacement notification result. A lost
response is uncertain and retries the identical body with a fresh signed nonce.
After confirming the cause and outcome against MS-02, an operator may reset only
the automation-owned row:

```sql
UPDATE callback SET state='PENDING', attempts=0, next_attempt_at=now(),
    lease_until=NULL, lease_token=NULL
WHERE environment=:environment AND command_id=:command_id AND state='FAILED';
```

Never mutate a committed callback body or notification receipt. Retain nonce and
conflict records for review; future retention must preserve the full accepted
freshness window. Nonlocal TLS, broker ACLs, secret rotation, deployment ownership
and an external notification provider require separate deployment acceptance.
