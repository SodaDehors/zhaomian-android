"""Local structural checker for Capture-Trace.ps1's uncompressed ftrace format.

Uses the public Perfetto protobuf field numbers; no third-party Python modules.
This is a targeted evidence checker, not a replacement for Trace Processor.
"""
import argparse
import collections
import csv
import json
import re
from pathlib import Path


def varint(data, offset):
    value = 0
    for shift in range(0, 70, 7):
        if offset >= len(data):
            raise ValueError('Truncated protobuf varint')
        byte = data[offset]
        offset += 1
        value |= (byte & 127) << shift
        if byte < 128:
            return value, offset
    raise ValueError('Oversized protobuf varint')


def fields(data):
    offset = 0
    while offset < len(data):
        key, offset = varint(data, offset)
        number, wire = key >> 3, key & 7
        if number == 0:
            raise ValueError('Invalid protobuf field zero')
        if wire == 0:
            value, offset = varint(data, offset)
        elif wire in (1, 2, 5):
            size = {1: 8, 5: 4}.get(wire)
            if wire == 2:
                size, offset = varint(data, offset)
            if size > len(data) - offset:
                raise ValueError('Truncated protobuf field')
            value = data[offset:offset + size]
            offset += size
        else:
            raise ValueError(f'Unsupported protobuf wire type {wire}')
        yield number, wire, value


def inspect(path, require_remote=False, measurements_csv=None):
    if path.stat().st_size > 128 * 1024 * 1024:
        raise ValueError('This checker is limited to traces up to 128 MiB')
    markers, switches = [], []
    counts = collections.Counter()
    # Trace.packet=1 -> TracePacket.ftrace_events=1 -> FtraceEventBundle.event=2.
    for number, wire, packet in fields(path.read_bytes()):
        if number != 1 or wire != 2:
            continue
        counts['packets'] += 1
        for field, kind, bundle in fields(packet):
            if field == 50 and kind == 2:
                raise ValueError('Compressed packets require Trace Processor; capture without compression')
            if field != 1 or kind != 2:
                continue
            for event_id, event_wire, event in fields(bundle):
                if event_id != 2 or event_wire != 2:
                    continue
                items = dict((f, v) for f, _, v in fields(event))
                timestamp, tid = items.get(1, 0), items.get(2, 0)
                if 4 in items:  # FtraceEvent.sched_switch.
                    sched = dict((f, v) for f, _, v in fields(items[4]))
                    switches.append((sched.get(2, -1), sched.get(6, -1)))
                counts['binder_transactions'] += 50 in items
                counts['binder_received'] += 51 in items
                if 3 in items:  # PrintFtraceEvent.buf=2.
                    print_fields = dict((f, v) for f, _, v in fields(items[3]))
                    text = print_fields.get(2, b'').decode('utf-8', errors='replace').rstrip('\x00\n')
                    markers.append((timestamp, tid, text))
    stacks, async_starts, slices, async_slices = collections.defaultdict(list), {}, [], []
    for timestamp, tid, text in sorted(markers):
        parts = text.split('|')
        if parts[0] == 'B' and len(parts) >= 3:
            stacks[tid].append((timestamp, int(parts[1]), '|'.join(parts[2:])))
        elif parts[0] == 'E' and stacks[tid]:
            start, pid, label = stacks[tid].pop()
            if label.startswith('zm.'):
                slices.append(dict(name=label, pid=pid, tid=tid, start_ns=start, end_ns=timestamp, duration_ns=timestamp-start))
        elif parts[0] in ('S', 'F') and len(parts) >= 4 and parts[2].startswith('zm.'):
            key = (parts[1], parts[2], parts[3])
            if parts[0] == 'S':
                async_starts[key] = timestamp
            elif key in async_starts:
                start = async_starts.pop(key)
                async_slices.append(dict(name=parts[2], pid=int(parts[1]), tid=tid, start_ns=start,
                                         end_ns=timestamp, duration_ns=timestamp-start))
    stage_counts = collections.Counter(s['name'].split('.')[1] for s in slices)
    instrumented_tids = {s['tid'] for s in slices}
    app_switches = sum(a in instrumented_tids or b in instrumented_tids for a, b in switches)
    frames, ui, ipc, remote, queue = {}, {}, {}, {}, {}
    for s in slices + async_slices:
        match = re.fullmatch(r'zm\.(frame|ui|uiwait|ipc|remote)\.([0-9a-f]{8})\.f(\d+)(?:\.req(\d+))?', s['name'])
        if match:
            stage, session, frame, request = match.groups()
            target = dict(frame=frames, ui=ui, uiwait=queue, ipc=ipc, remote=remote)[stage]
            target[(session, frame)] = (s, request)
    correlated = []
    for key in frames.keys() & ui.keys() & queue.keys():
        frame, _ = frames[key]
        submitted, _ = ui[key]
        waiting, _ = queue[key]
        if not (frame['start_ns'] <= waiting['start_ns'] <= waiting['end_ns'] <= submitted['start_ns']):
            continue
        item = dict(session=key[0], frame_id=int(key[1]), app_pid=frame['pid'],
                    worker_tid=frame['tid'], ui_tid=submitted['tid'],
                    frame_ms=frame['duration_ns']/1e6, ui_wait_ms=waiting['duration_ns']/1e6)
        if key in ipc and key in remote:
            call, request = ipc[key]
            service, service_request = remote[key]
            if request != service_request or call['pid'] == service['pid']:
                continue
            if not (call['start_ns'] <= service['start_ns'] <= service['end_ns'] <= call['end_ns']):
                continue
            item.update(request_id=int(request), service_pid=service['pid'], service_tid=service['tid'],
                        ipc_ms=call['duration_ns']/1e6, service_ms=service['duration_ns']/1e6)
        if not require_remote or 'service_pid' in item:
            correlated.append(item)
    checks = dict(application_frames=stage_counts['frame'] > 0, detection_sections=stage_counts['detect'] > 0,
                  ui_sections=stage_counts['ui'] > 0, kernel_scheduling=len(switches) > 0,
                  scheduling_on_instrumented_threads=app_switches > 0,
                  complete_correlated_frames=len(correlated) > 0)
    if require_remote:
        checks['remote_sections'] = stage_counts['remote'] > 0
        checks['binder_events'] = counts['binder_transactions'] > 0 and counts['binder_received'] > 0
    csv_matches = 0
    if measurements_csv is not None:
        with measurements_csv.open(encoding='utf-8-sig', newline='') as stream:
            raw_rows = list(csv.DictReader(stream))
        rows = {(r['session'][:8], r['frame_id']): r for r in raw_rows}
        checks['csv_unique_frames'] = len(rows) == len(raw_rows) and len(rows) > 0
        for item in correlated:
            key = (item['session'], str(item['frame_id']))
            row = rows.get(key)
            if row is None or row['outcome'] != 'displayed':
                continue
            frame, _ = frames[key]
            submitted, _ = ui[key]
            waiting, _ = queue[key]
            matches = (int(row['callback_ns']) <= frame['start_ns'] and
                       int(row['analysis_end_ns']) <= frame['end_ns'] and
                       submitted['start_ns'] <= int(row['ui_published_ns']) <= submitted['end_ns'] and
                       int(row['ui_queued_ns']) <= waiting['start_ns'] <= waiting['end_ns'] <= int(row['ui_published_ns']))
            if 'request_id' in item:
                call, _ = ipc[key]
                service, _ = remote[key]
                matches = matches and (int(row['request_id']) == item['request_id'] and
                    int(row['inference_start_ns']) <= call['start_ns'] <= call['end_ns'] <= int(row['inference_end_ns']) and
                    service['duration_ns'] <= int(row['server_duration_ns']))
            csv_matches += bool(matches)
        checks['all_correlated_frames_match_csv'] = len(correlated) > 0 and csv_matches == len(correlated)
    report = dict(suite='zhaomian-perfetto-inspection-v1', trace=path.name,
                  failed=sum(not passed for passed in checks.values()), checks=checks,
                  stage_counts=dict(stage_counts), async_ui_waits=len(async_slices),
                  sched_switches=len(switches), instrumented_thread_switches=app_switches,
                  binder_transactions=counts['binder_transactions'],
                  correlated_frames=len(correlated), csv_matched_frames=csv_matches,
                  examples=sorted(correlated, key=lambda r: r['frame_id'])[:5],
                  limits='Selected ftrace protobuf fields only; no complete trace health, loss, HAL/driver attribution or performance comparison')
    path.with_suffix('.inspection.json').write_text(json.dumps(report, indent=2), encoding='utf-8')
    with path.with_suffix('.slices.csv').open('w', encoding='utf-8', newline='') as stream:
        writer = csv.DictWriter(stream, fieldnames=['name', 'pid', 'tid', 'start_ns', 'end_ns', 'duration_ns'])
        writer.writeheader()
        writer.writerows(sorted(slices + async_slices, key=lambda s: s['start_ns']))
    return report


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('trace', type=Path)
    parser.add_argument('--require-remote', action='store_true')
    parser.add_argument('--measurements-csv', type=Path)
    args = parser.parse_args()
    report = inspect(args.trace, args.require_remote, args.measurements_csv)
    print(json.dumps(report, indent=2))
    raise SystemExit(0 if report['failed'] == 0 else 1)
