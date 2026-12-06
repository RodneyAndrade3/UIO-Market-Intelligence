"""Read-only acceptance evidence for the first real n8n command in QA."""
import argparse
from datetime import datetime
import json
from pathlib import Path
from uuid import NAMESPACE_URL, UUID, uuid5

from verify_studies_relay import QUEUE, offsets, queues, require


def adapter_sql(command_id):
    command_id = str(UUID(command_id))
    return f"""BEGIN TRANSACTION READ ONLY;
SELECT jsonb_build_object(
 'receipts',(SELECT coalesce(jsonb_agg(jsonb_build_object('command',command,'state',state,
              'execution_id',execution_id)),'[]'::jsonb)
             FROM receipt WHERE environment='qa' AND command_id='{command_id}'),
 'executions',(SELECT coalesce(jsonb_agg(execution_id),'[]'::jsonb)
               FROM execution_attempt WHERE environment='qa' AND command_id='{command_id}'),
 'notifications',(SELECT coalesce(jsonb_agg(notification_id),'[]'::jsonb)
                  FROM notification WHERE environment='qa' AND command_id='{command_id}'),
 'callbacks',(SELECT coalesce(jsonb_agg(jsonb_build_object('body',body::jsonb,'state',state,
             'http_status',last_status,'attempts',attempts,'leased',lease_until IS NOT NULL)),'[]'::jsonb)
              FROM callback WHERE environment='qa' AND command_id='{command_id}'),
 'quarantined',(SELECT count(*) FROM quarantine));
COMMIT;
"""


def iso(value):
    parsed = datetime.fromisoformat(value)
    require(parsed.tzinfo is not None, 'The callback timestamp is missing its time zone.')
    return parsed


def verify(before, after, adapter):
    prior = before['db']
    later = after['db']
    ready = {'ready': 1, 'unacknowledged': 0, 'consumers': 0}
    require(prior['pending_outbox'] == prior['outcomes'] == 0 and len(prior['commands']) == 1
            and prior['outbox'] == {'state': 'DELIVERED', 'published': True, 'leased': False}
            and queues(before)[QUEUE] == ready and not any(queues(before)[QUEUE + '.failed'].values()),
            'Baseline must contain only the original command ready for n8n.')
    require(all(prior[k] == later[k] for k in ('fact', 'outbox', 'pending_outbox', 'receipts', 'inbox', 'commands'))
            and offsets(before) == offsets(after), 'The original Kafka event or command changed during automation.')
    final_queues = queues(after)
    require(final_queues[QUEUE]['ready'] == final_queues[QUEUE]['unacknowledged'] == 0
            and final_queues[QUEUE]['consumers'] == 1 and not any(final_queues[QUEUE + '.failed'].values()),
            'Expected one active n8n consumer, an empty queue and an empty DLQ.')

    command = prior['commands'][0]['body']
    require(len(adapter['receipts']) == len(adapter['executions']) == len(adapter['notifications'])
            == len(adapter['callbacks']) == 1 and adapter['quarantined'] == 0,
            'Expected one workflow execution, receipt, notification and callback.')
    receipts = adapter['receipts'][0]
    execution = adapter['executions'][0]
    notification = str(uuid5(NAMESPACE_URL, f"uio:qa:{command['commandId']}"))
    require(receipts['command'] == command and receipts['state'] == 'NOTIFIED'
            and receipts['execution_id'] == execution and execution.isascii() and execution.isdigit()
            and adapter['notifications'] == [notification], 'The adapter did not notify exactly once for the original command.')

    callback = adapter['callbacks'][0]
    body = callback['body']
    require(callback['state'] == 'DELIVERED' and callback['http_status'] == 200 and callback['attempts'] == 1
            and callback['leased'] is False and all(body[k] == command[k] for k in ('commandId', 'eventId', 'correlationId', 'environment'))
            and body['schemaVersion'] == 1 and body['status'] == 'NOTIFIED' and body['executionId'] == execution
            and body['notificationId'] == notification, 'The callback did not deliver the original command on its first attempt.')

    require(later['outcomes'] == 1 and later['outcome_conflicts'] == 0 and len(later['outcome_bodies']) == 1,
            'MS-02 must persist one callback outcome without conflicts.')
    persisted = later['outcome_bodies'][0]
    require(set(persisted) == set(body) and
            all(persisted[key] == value for key, value in body.items() if key != 'completedAt')
            and iso(persisted['completedAt']) == iso(body['completedAt']),
            'MS-02 persisted a different notification result.')
    require(after['invalid_signature_http_status'] == 401, 'MS-01 did not reject the deliberately invalid signature.')
    return {'workflow_executions': 1, 'notifications': 1, 'valid_callback_http_status': 200,
            'invalid_signature_http_status': 401, 'persisted_ms02_outcomes': 1, 'remaining_rabbit_commands': 0}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    actions = parser.add_subparsers(dest='action', required=True)
    sql = actions.add_parser('adapter-sql')
    sql.add_argument('command_id')
    verify_args = actions.add_parser('verify')
    for name in ('before', 'after', 'adapter'):
        verify_args.add_argument(name, type=Path)
    args = parser.parse_args()
    try:
        if args.action == 'adapter-sql':
            print(adapter_sql(args.command_id))
        else:
            snapshots = (json.loads(getattr(args, name).read_text(encoding='utf-8-sig'))
                         for name in ('before', 'after', 'adapter'))
            print(json.dumps(verify(*snapshots)))
    except (AttributeError, KeyError, TypeError, ValueError, OSError) as error:
        parser.exit(1, f'QA n8n evidence rejected: {error}\n')


if __name__ == '__main__':
    main()
