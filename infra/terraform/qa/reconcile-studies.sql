-- Execute with a read-only libpq service after producers and consumers are quiesced.
-- Store this JSON privately with the encrypted owner-database recovery set.
BEGIN TRANSACTION ISOLATION LEVEL REPEATABLE READ READ ONLY;
SELECT json_build_object(
  'environment', 'qa',
  'accepted', coalesce((SELECT json_agg(json_build_object(
    'commandId', command_id, 'eventId', event_id, 'state', delivery_state, 'body', body
  )) FROM studies.notification_command WHERE environment = 'qa'), '[]'::json),
  'outbox', coalesce((SELECT json_agg(json_build_object(
    'eventId', event_id, 'state', delivery_state, 'payload', payload
  )) FROM studies.outbox WHERE environment = 'qa'), '[]'::json),
  'inbox', coalesce((SELECT json_agg(json_build_object(
    'id', id, 'topic', topic, 'partition', partition_id, 'offset', record_offset, 'state', delivery_state
  )) FROM studies.event_inbox), '[]'::json)
);
COMMIT;
