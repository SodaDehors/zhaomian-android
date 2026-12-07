"""Sample app process CPU ticks with device-uptime read brackets (debug APK only)."""
import argparse
import csv
from datetime import datetime, timezone
import importlib.util
import json
import math
from pathlib import Path
import re
import subprocess
import time

spec = importlib.util.spec_from_file_location('resources', Path(__file__).with_name('Capture-Resources.py'))
resources = importlib.util.module_from_spec(spec)
spec.loader.exec_module(resources)


def stat(raw, pid):
    match = re.fullmatch(r'(\d+) \((.*)\) ([A-Za-z]) (.+)', raw.strip())
    if not match or int(match[1]) != pid:
        raise ValueError('Invalid stat PID/format')
    fields = match[4].split()  # begins with field 4 (ppid)
    if len(fields) < 19:
        raise ValueError('Truncated stat')
    values = [fields[i] for i in (10, 11, 18)]  # fields 14, 15, 22
    if not all(re.fullmatch(r'[0-9]+', v) for v in values):
        raise ValueError('Invalid CPU ticks/start time')
    return dict(pid=pid, user=int(values[0]), system=int(values[1]), start=int(values[2]))


def snapshot(raw, pid, process, before, after):
    first, rest = raw.split('\n', 1)
    command, second = rest.split('\0', 1)
    second = second.lstrip('\0')
    if command != process:
        raise ValueError('Process command line mismatch')
    a, b = stat(first, pid), stat(second, pid)
    if a['start'] != b['start'] or b['user'] < a['user'] or b['system'] < a['system']:
        raise ValueError('Process changed during read')
    if not all(math.isfinite(v) and v >= 0 for v in (before, after)) or after < before:
        raise ValueError('Invalid device time bracket')
    return dict(a, before=before, after=after)


def uptime(raw):
    values = raw.split()
    if len(values) != 2 or not all(re.fullmatch(r'[0-9]+\.[0-9]{2}', v) for v in values):
        raise ValueError('Unsupported uptime precision/format')
    return float(values[0])


def difference(previous, current, hz):
    if hz <= 0:
        raise ValueError('Invalid clock tick frequency')
    if previous is None:
        return {'status': 'baseline'}
    if (previous['pid'], previous['start']) != (current['pid'], current['start']):
        return {'status': 'process_changed'}
    du, ds = current['user'] - previous['user'], current['system'] - previous['system']
    if du < 0 or ds < 0:
        raise ValueError('CPU counters decreased')
    # Uptime text has 0.01s precision. Widen brackets by one tick of that text.
    lower = current['before'] - previous['after'] - .01
    upper = current['after'] - previous['before'] + .01
    if lower <= 0 or upper <= 0:
        raise ValueError('Overlapping or reversed time brackets')
    elapsed = ((current['before'] + current['after']) - (previous['before'] + previous['after'])) / 2
    seconds = (du + ds) / hz
    return {'status': 'measured', 'delta_user_ticks': du, 'delta_system_ticks': ds,
        'interval_mid_s': elapsed, 'interval_min_s': lower, 'interval_max_s': upper,
        'cpu_percent': 100 * seconds / elapsed,
        'cpu_time_bracket_low_percent': 100 * seconds / upper,
        'cpu_time_bracket_high_percent': 100 * seconds / lower}


COLUMNS = ('sample', 'role', 'pid', 'status', 'start_ticks', 'user_ticks', 'system_ticks',
    'uptime_before_s', 'uptime_after_s', 'delta_user_ticks', 'delta_system_ticks',
    'interval_mid_s', 'interval_min_s', 'interval_max_s', 'cpu_percent',
    'cpu_time_bracket_low_percent', 'cpu_time_bracket_high_percent')


def capture(args):
    args.output.mkdir(parents=True, exist_ok=False)
    report = {'schema': 'zhaomian-proc-cpu-v1', 'status': 'starting',
        'started_utc': datetime.now(timezone.utc).isoformat(), 'serial': args.serial,
        'operator_declared': {'mode': args.mode, 'workload': args.workload, 'notes': args.notes},
        'requested_seconds': args.seconds, 'requested_interval': args.interval,
        'limits': ['CPU uses delta(utime+stime)/CLK_TCK/device uptime interval; 100% is one CPU, may exceed 100%.',
            'Time bracket bounds cover read timing/uptime precision, not tick-accounting error or statistical confidence.',
            'Sequential process reads; includes app polling disturbance; no synchronized sum or mode ranking.',
            'No face skips full MiniFASNet/EdgeFace inference. Operator labels are not runtime attestation.',
            'Requires installed debuggable app run-as; reads only named app processes.']}
    adb = resources.Adb(args.adb, args.serial)
    errors, measured, previous = 0, {r: 0 for r in resources.ROLES}, {}
    absent = {r: 0 for r in resources.ROLES}
    try:
        if adb.call('get-state').strip() != 'device':
            raise ValueError('Device unavailable')
        hz_raw = adb.call('shell', 'getconf', 'CLK_TCK')
        (args.output / 'clock-ticks.txt').write_text(hz_raw, encoding='utf-8')
        if not re.fullmatch(r'[1-9][0-9]*', hz_raw.strip()):
            raise ValueError('Invalid CLK_TCK')
        hz = int(hz_raw)
        report['clock_ticks_per_second'] = hz
        report['device'] = {key: adb.call('shell', 'getprop', prop).strip() for key, prop in
            (('fingerprint', 'ro.build.fingerprint'), ('sdk', 'ro.build.version.sdk'))}
        begin, tick = time.monotonic(), 0
        with (args.output / 'process-cpu.csv').open('w', newline='', encoding='utf-8-sig') as stream:
            writer = csv.DictWriter(stream, fieldnames=COLUMNS)
            writer.writeheader()
            while time.monotonic() - begin < args.seconds:
                round_start = time.monotonic()
                tick += 1
                for role, process in resources.ROLES.items():
                    row = {'sample': tick, 'role': role, 'status': 'unavailable'}
                    try:
                        pid = resources.parse_pid(adb.call('shell', 'pidof', process, missing_ok=True))
                        row['pid'] = pid
                        if pid is None:
                            absent[role] += 1
                            previous.pop(role, None)
                            row['status'] = 'process_absent'
                        else:
                            before = adb.call('shell', 'cat', '/proc/uptime')
                            raw = adb.call('exec-out', 'run-as', resources.PACKAGE, 'cat',
                                f'/proc/{pid}/stat', f'/proc/{pid}/cmdline', f'/proc/{pid}/stat')
                            after = adb.call('shell', 'cat', '/proc/uptime')
                            evidence = {'pid': pid, 'process': process, 'uptime_before_raw': before,
                                'proc_raw': raw, 'uptime_after_raw': after}
                            (args.output / f'snapshot-{tick:04}-{role}.json').write_text(
                                json.dumps(evidence, indent=2) + '\n', encoding='utf-8')
                            current = snapshot(raw, pid, process, uptime(before), uptime(after))
                            row.update(start_ticks=current['start'], user_ticks=current['user'],
                                system_ticks=current['system'], uptime_before_s=current['before'], uptime_after_s=current['after'])
                            row.update(difference(previous.get(role), current, hz))
                            previous[role] = current
                            measured[role] += row['status'] == 'measured'
                    except (ValueError, RuntimeError, subprocess.TimeoutExpired) as error:
                        errors += 1
                        previous.pop(role, None)
                        (args.output / f'error-{tick:04}-{role}.txt').write_text(str(error), encoding='utf-8')
                    writer.writerow(row)
                stream.flush()
                remaining = min(round_start + args.interval - time.monotonic(), args.seconds - (time.monotonic() - begin))
                if remaining > 0:
                    time.sleep(remaining)
        required = ('main', 'inference') if args.mode == 'REMOTE' else ('main',)
        report.update(status='recorded' if not errors and all(measured[r] and not absent[r] for r in required) else 'incomplete',
            errors=errors, measured_intervals=measured, absent_rounds=absent, rounds=tick, elapsed_s=time.monotonic() - begin)
    except KeyboardInterrupt:
        report.update(status='interrupted')
    except (ValueError, RuntimeError, OSError, subprocess.TimeoutExpired) as error:
        report.update(status='failed', error=str(error))
    finally:
        report['finished_utc'] = datetime.now(timezone.utc).isoformat()
        (args.output / 'capture.json').write_text(json.dumps(report, indent=2) + '\n', encoding='utf-8')
    print(json.dumps(report))
    return 0 if report['status'] == 'recorded' else 1


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--serial', required=True)
    parser.add_argument('--mode', choices=('LOCAL', 'REMOTE'), required=True)
    parser.add_argument('--workload', choices=('no-face', 'live-face'), required=True)
    parser.add_argument('--notes', required=True)
    parser.add_argument('--seconds', type=int, choices=range(5, 301), default=60)
    parser.add_argument('--interval', type=float, default=2)
    parser.add_argument('--adb', type=Path, default=Path('D:/DevTools/AndroidSDK/platform-tools/adb.exe'))
    parser.add_argument('--output', type=Path, required=True)
    args = parser.parse_args()
    if not math.isfinite(args.interval) or not 1 <= args.interval <= 30 or not args.notes.strip():
        parser.error('Require interval 1..30 and nonempty notes')
    raise SystemExit(capture(args))
