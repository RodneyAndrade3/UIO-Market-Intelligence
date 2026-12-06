"""Read-only evidence contract for the first QA MS-02 relay activation."""
import argparse
import hashlib
import json
from pathlib import Path
from uuid import UUID


TOPIC = 'uio.qa.studies.StudyCreated.v1'
QUEUE = 'uio.qa.n8n.study-registration.v1'


def require(ok, message):
    if not ok:
        raise ValueError(message)


def evidence_sql(event_id):
    # Only the restored target event is selected. The caller authenticates as
    # the existing non-admin Studies owner over verified database TLS.
    event_id = str(UUID(event_id))
    return f"""BEGIN TRANSACTION READ ONLY;
SET LOCAL TIME ZONE 'UTC';
WITH original AS (
 SELECT * FROM studies.outbox WHERE environment='qa' AND event_id='{event_id}'
), fact AS (
 SELECT jsonb_build_object('eventId',event_id,'eventType',event_type,'schemaVersion',schema_version,
  'environment',environment,'aggregateId',aggregate_id,'aggregateVersion',aggregate_version,
  'correlationId',correlation_id,'occurredAt',occurred_at,'payload',payload) AS body FROM original
)
SELECT jsonb_build_object(
 'fact',(SELECT body FROM fact),
 'outbox',(SELECT jsonb_build_object('state',delivery_state,'published',published_at IS NOT NULL,
  'leased',lease_until IS NOT NULL) FROM original),
 'pending_outbox',(SELECT count(*) FROM studies.outbox WHERE environment='qa'
  AND (delivery_state<>'DELIVERED' OR published_at IS NULL)),
 'receipts',(SELECT coalesce(jsonb_agg(event_body),'[]'::jsonb) FROM studies.event_receipt
  WHERE environment='qa' AND event_id='{event_id}'),
 'inbox',(SELECT coalesce(jsonb_agg(jsonb_build_object('topic',i.topic,'partition',i.partition_id,
  'offset',i.record_offset,'key',i.record_key,'state',i.delivery_state,'body',i.body)),'[]'::jsonb)
  FROM studies.event_inbox i JOIN original o ON i.record_key=o.aggregate_id::text AND i.topic='{TOPIC}'),
 'commands',(SELECT coalesce(jsonb_agg(jsonb_build_object('id',command_id,'body',body,
  'state',delivery_state,'dispatched',dispatched_at IS NOT NULL)),'[]'::jsonb)
  FROM studies.notification_command WHERE environment='qa' AND event_id='{event_id}'),
 'outcomes',(SELECT count(*) FROM studies.notification_outcome n JOIN studies.notification_command c
  ON n.command_id=c.command_id WHERE c.environment='qa' AND c.event_id='{event_id}'),
 'outcome_bodies',(SELECT coalesce(jsonb_agg(n.body),'[]'::jsonb)
  FROM studies.notification_outcome n JOIN studies.notification_command c ON n.command_id=c.command_id
  WHERE c.environment='qa' AND c.event_id='{event_id}'),
 'outcome_conflicts',(SELECT count(*) FROM studies.notification_outcome_conflict n JOIN studies.notification_command c
  ON n.command_id=c.command_id WHERE c.environment='qa' AND c.event_id='{event_id}')
);
COMMIT;
"""


def database_snapshot(db):
    # Fingerprint the complete event on the private host before returning
    # evidence. The authored study text does not leave the database probe.
    def fingerprint(event):
        if event is None:
            return None
        payload = event['payload']
        return {**{key: value for key, value in event.items() if key != 'payload'},
                'ownerAccountId': payload['study']['ownerAccountId'],
                'payload_sha256': hashlib.sha256(
                    json.dumps(payload, sort_keys=True, separators=(',', ':')).encode()).hexdigest()}

    return {**db, 'fact': fingerprint(db['fact']),
            'receipts': [fingerprint(event) for event in db['receipts']],
            'inbox': [{**record, 'body': fingerprint(json.loads(record['body']))} for record in db['inbox']]}


def offsets(snapshot):
    values = snapshot['kafka_end_offsets']
    require(set(values) == {'0', '1', '2'} and all(type(n) is int and n >= 0 for n in values.values()),
            'Kafka evidence is missing one or more partition offsets.')
    return values


def queues(snapshot):
    actual = snapshot['rabbit_queues']
    require(set(actual) == {QUEUE, QUEUE + '.failed'}
            and all(set(row) == {'ready', 'unacknowledged', 'consumers'} for row in actual.values())
            and all(type(value) is int and value >= 0 for row in actual.values() for value in row.values()),
            'Missing or invalid RabbitMQ queue evidence.')
    return actual


def verify_baseline(before):
    db = before['db']
    event = db['fact']
    require(event['environment'] == 'qa' and event['eventType'] == 'StudyCreated'
            and event['schemaVersion'] == 1, 'Baseline must identify the restored QA StudyCreated event.')
    UUID(event['eventId'])
    require(db['outbox'] == {'state': 'PENDING', 'published': False, 'leased': False}
            and db['pending_outbox'] == 1 and db['outcomes'] == 0
            and all(db[name] == [] for name in ('receipts', 'inbox', 'commands')),
            'The original event must be the sole pending outbox row before activation.')
    offsets(before)
    require(all(not any(row.values()) for row in queues(before).values()),
            'Both RabbitMQ queues must be empty with zero consumers before activation.')


def verify(before, after):
    verify_baseline(before)
    event = before['db']['fact']
    db = after['db']
    require(db['fact'] == event and db['outbox'] == {'state': 'DELIVERED', 'published': True, 'leased': False}
            and db['pending_outbox'] == 0, 'The original outbox event was changed or not confirmed.')
    require(db['receipts'] == [event] and len(db['inbox']) == len(db['commands']) == 1,
            'Expected one matching receipt, inbox record and logical command.')
    start, finish = offsets(before), offsets(after)
    delta = {p: finish[p] - start[p] for p in start}
    require(sorted(delta.values()) == [0, 0, 1], 'Expected one physical Kafka record during this QA trial.')
    partition = next(p for p, n in delta.items() if n == 1)
    record = {'topic': TOPIC, 'partition': int(partition), 'offset': start[partition],
              'key': event['aggregateId'], 'state': 'DELIVERED'}
    inbox = db['inbox'][0]
    require(inbox['body'] == event
            and {k: v for k, v in inbox.items() if k != 'body'} == record,
            'The persisted Kafka record did not retain the original event and aggregate identity.')
    command = db['commands'][0]
    body = command['body']
    identity = f"NotifyStudyRegistered:v1:qa:{event['eventId']}".encode()
    expected_id = str(UUID(bytes=hashlib.md5(identity).digest(), version=3))
    require(command['id'] == body['commandId'] == expected_id and command['state'] == 'DELIVERED'
            and command['dispatched'] is True and body['eventId'] == event['eventId']
            and body['correlationId'] == event['correlationId'] and body['environment'] == 'qa'
            and body['commandType'] == 'NotifyStudyRegistered' and body['schemaVersion'] == 1
            and body['recipient'] == 'n8n.study-registration.v1'
            and body['payload'] == {'studyId': event['aggregateId'],
                                    'ownerAccountId': event['ownerAccountId']},
            'The confirmed command does not match the original event.')
    q = queues(after)
    require(q[QUEUE] == {'ready': 1, 'unacknowledged': 0, 'consumers': 0}
            and not any(q[QUEUE + '.failed'].values()) and db['outcomes'] == 0,
            'Expected one unconsumed RabbitMQ command, an empty DLQ and no notification outcome.')
    return {'original_event_preserved': True, 'kafka_records_added': 1, 'logical_commands': 1,
            'rabbit_commands_ready': 1, 'automation_consumers': 0}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    action = parser.add_subparsers(dest='action', required=True)
    sql = action.add_parser('sql')
    sql.add_argument('event_id')
    baseline = action.add_parser('baseline')
    baseline.add_argument('before', type=Path)
    check = action.add_parser('verify')
    check.add_argument('before', type=Path)
    check.add_argument('after', type=Path)
    args = parser.parse_args()
    try:
        if args.action == 'sql':
            print(evidence_sql(args.event_id))
            return
        before = json.loads(args.before.read_text(encoding='utf-8'))
        if args.action == 'baseline':
            verify_baseline(before)
            print(json.dumps({'one_original_event_pending': True}))
        else:
            after = json.loads(args.after.read_text(encoding='utf-8'))
            print(json.dumps(verify(before, after)))
    except (KeyError, ValueError, TypeError, OSError) as error:
        parser.exit(1, f'QA relay evidence rejected: {error}\n')


if __name__ == '__main__':
    main()
