"""Run a bounded synthetic workload and record shareable JSON and JUnit."""
from concurrent.futures import ThreadPoolExecutor
import json
from math import ceil
import time
from xml.etree import ElementTree


def run_load(output, suite_name, operations, invoke, verify, *, duration, rps=5, workers=4,
             max_p95_seconds=2, metadata=None):
    """Invoke the repeating operation mix in fixed-size waves without an unbounded queue."""
    total = duration * rps
    mix = tuple(dict.fromkeys(operations))
    if not mix or total < len(operations) or workers < 1 or rps < 1:
        raise ValueError('The load must schedule every operation with positive rate and concurrency')
    output.mkdir(parents=True, exist_ok=True)

    def sample(index, scheduled):
        operation = operations[index % len(operations)]
        started = time.monotonic()
        error = None
        try:
            invoke(index, operation)
        except Exception as failure:
            # Record only the exception type. Requests and responses can contain test credentials.
            error = type(failure).__name__
        return {'operation': operation, 'seconds': time.monotonic() - started,
                'queueSeconds': max(0.0, started - scheduled), 'error': error}

    began = time.monotonic()
    samples = []
    stopped_early = False
    unexpected = 0
    with ThreadPoolExecutor(max_workers=workers) as pool:
        for first in range(0, total, workers):
            scheduled = began + first / rps
            time.sleep(max(0.0, scheduled - time.monotonic()))
            if time.monotonic() - scheduled > 2:
                stopped_early = True
                break
            wave = range(first, min(first + workers, total))
            batch = list(pool.map(lambda index: sample(index, scheduled), wave))
            samples.extend(batch)
            unexpected += sum(row['error'] is not None for row in batch)
            if unexpected >= 5:
                stopped_early = True
                break
    if not stopped_early:
        time.sleep(max(0.0, began + duration - time.monotonic()))
    elapsed = time.monotonic() - began

    metrics = {}
    for name in mix:
        rows = [row for row in samples if row['operation'] == name]
        latency = sorted(row['seconds'] for row in rows)
        metrics[name] = {'requests': len(rows),
                         'p50Seconds': latency[ceil(len(rows) * .50) - 1] if rows else None,
                         'p95Seconds': latency[ceil(len(rows) * .95) - 1] if rows else None,
                         'maximumSeconds': latency[-1] if rows else None,
                         'unexpectedErrors': sum(row['error'] is not None for row in rows)}
    operation_passed = {
        operation: bool(measured['requests'] and measured['unexpectedErrors'] == 0
                        and measured['p95Seconds'] <= max_p95_seconds)
        for operation, measured in metrics.items()
    }
    try:
        integrity = verify()
    except Exception as failure:
        integrity = {f'integrity_probe_{type(failure).__name__}': False}
    workload_passed = (
        len(samples) == total and not stopped_early
        and all(row['queueSeconds'] <= 2 for row in samples)
    )
    passed = workload_passed and all(operation_passed.values()) and all(integrity.values())
    report = {
        'suite': suite_name, 'environment': 'isolated synthetic fixture',
        'targetRequestsPerSecond': rps, 'plannedSeconds': duration, 'elapsedSeconds': elapsed,
        'maximumConcurrency': workers, 'dispatch': 'bounded waves',
        'stopCriteria': 'five unexpected results or a dispatch delay over two seconds',
        'maximumRequests': total, 'actualRequests': len(samples),
        'actualRequestsPerSecond': len(samples) / elapsed, 'unexpectedErrors': unexpected,
        'maxP95SecondsPerOperation': max_p95_seconds, 'stoppedEarly': stopped_early,
        'operations': metrics, 'integrity': integrity, 'passed': passed, 'samples': samples
    }
    if metadata is not None:
        report['fixture'] = metadata
    (output / 'load.json').write_text(json.dumps(report, indent=2) + '\n', encoding='utf-8')
    cases = {
        **{f'operation_{name}': passed for name, passed in operation_passed.items()},
        'bounded_workload_completed': workload_passed,
        **integrity
    }
    suite = ElementTree.Element('testsuite', name=suite_name, tests=str(len(cases)),
                                failures=str(sum(not result for result in cases.values())),
                                time=f'{elapsed:.6f}')
    for name, result in cases.items():
        case = ElementTree.SubElement(suite, 'testcase', classname=suite_name, name=name)
        if not result:
            ElementTree.SubElement(case, 'failure', message='Load or integrity check did not pass')
    ElementTree.ElementTree(suite).write(output / 'load-junit.xml', encoding='utf-8', xml_declaration=True)
    if not passed:
        raise AssertionError(f'{suite_name} did not meet its load or integrity bounds; see {output / "load.json"}')
    print(f'{suite_name}: {total} requests across {len(operations)} scheduled slots per cycle; evidence in {output}')
