"""Fail closed before any cold copy; only disposable fixture containers are supplied."""
from concurrent.futures import ThreadPoolExecutor
import json


# Kafka 4.1.2 KafkaBroker.shutdown() gives controlled shutdown up to five minutes.
# Docker's kill deadline must leave time for the subsequent local log/metadata flush.
KAFKA_STOP_SECONDS = 420
RABBIT_STOP_SECONDS = 120


def stopped_inspections(docker, names):
    result = {}
    for member, container in names.items():
        item = json.loads(docker('inspect', container).stdout)[0]
        state = item['State']
        if (state['Running'] or state.get('OOMKilled') or state.get('Error')
                or state.get('Status') != 'exited' or state['ExitCode'] not in (0, 143)):
            raise AssertionError(f'Cold backup refused: {member} did not stop cleanly '
                                 f'(exit={state["ExitCode"]}, running={state["Running"]})')
        result[member] = item
    return result


def stop_for_cold_copy(docker, names):
    # Signal Kafka together, while controllers still exist. This is an offline
    # whole-cluster backup after draining, never a rolling maintenance procedure.
    def stop(member):
        seconds = KAFKA_STOP_SECONDS if member.startswith('kafka-') else RABBIT_STOP_SECONDS
        docker('stop', '--time', str(seconds), names[member], timeout=seconds + 30)

    kafka = [member for member in names if member.startswith('kafka-')]
    with ThreadPoolExecutor(max_workers=3) as pool:
        list(pool.map(stop, kafka))
    # Stop Rabbit in a known order, and restore its last member first.
    for member in names:
        if member.startswith('rabbitmq-'):
            stop(member)
    return stopped_inspections(docker, names)
