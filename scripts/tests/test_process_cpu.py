"""CPU parser, timing and capture failures; synthetic fixtures only."""
import argparse
import contextlib
import csv
import importlib.util
import io
import json
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

spec = importlib.util.spec_from_file_location('proc_cpu', Path(__file__).resolve().parents[1] / 'Capture-ProcessCpu.py')
cpu = importlib.util.module_from_spec(spec)
spec.loader.exec_module(cpu)


def stat(pid=101, user=100, system=20, start=30):
    fields = ['0'] * 19
    for i, value in ((10, user), (11, system), (18, start)):
        fields[i] = str(value)
    return f'{pid} (name with ) space) S ' + ' '.join(fields)


def raw(pid=101, process=cpu.resources.PACKAGE, **kwargs):
    return stat(pid, **kwargs) + '\n' + process + '\0' * 8 + stat(pid, **kwargs) + '\n'


class ProcessCpuTests(unittest.TestCase):
    def test_stat_fields_and_command_with_spaces_parentheses(self):
        self.assertEqual(cpu.stat(stat(), 101), {'pid': 101, 'user': 100, 'system': 20, 'start': 30})
        for invalid in (stat(pid=102), stat(user=-1), '101 (truncated) S 0'):
            with self.assertRaises(ValueError):
                cpu.stat(invalid, 101)

    def test_identity_double_read_and_uptime_validation(self):
        self.assertEqual(cpu.snapshot(raw(), 101, cpu.resources.PACKAGE, 10, 10.1)['user'], 100)
        changed = stat() + '\n' + cpu.resources.PACKAGE + '\0' + stat(start=31)
        for data, before, after in ((changed, 10, 10.1), (raw(process='wrong'), 10, 10.1),
                (raw(), 10, 9), (raw(), float('nan'), 10)):
            with self.assertRaises(ValueError):
                cpu.snapshot(data, 101, cpu.resources.PACKAGE, before, after)
        self.assertEqual(cpu.uptime('10.25 50.23\n'), 10.25)
        for bad in ('nan 0.00', '1.001 0.00', '-1.00 0.00', '1.00'):
            with self.assertRaises(ValueError):
                cpu.uptime(bad)

    def test_multicore_percentage_ticks_and_timing_bounds(self):
        a = cpu.snapshot(raw(user=100), 101, cpu.resources.PACKAGE, 10, 10.1)
        b = cpu.snapshot(raw(user=500), 101, cpu.resources.PACKAGE, 12, 12.1)
        result = cpu.difference(a, b, 100)
        self.assertAlmostEqual(result['cpu_percent'], 200)
        self.assertLess(result['cpu_time_bracket_low_percent'], 200)
        self.assertGreater(result['cpu_time_bracket_high_percent'], 200)
        self.assertEqual(result['delta_system_ticks'], 0)
        self.assertAlmostEqual(cpu.difference(a, b, 250)['cpu_percent'], 80)
        self.assertEqual(cpu.difference(a, dict(b, user=a['user']), 100)['cpu_percent'], 0)
        self.assertEqual(cpu.difference(None, b, 100)['status'], 'baseline')
        self.assertEqual(cpu.difference(a, dict(b, start=99), 100)['status'], 'process_changed')
        for current, hz in ((dict(b, user=0), 100), (dict(b, before=10, after=10.1), 100), (b, 0)):
            with self.assertRaises(ValueError):
                cpu.difference(a, current, hz)

    def test_capture_and_missing_service_do_not_report_false_success(self):
        class Clock:
            now = 0
            def monotonic(self): return self.now
            def sleep(self, value): self.now += value
        class Adb:
            missing = False
            count = 0
            clock = None
            def __init__(self, *unused): pass
            def call(self, *args, **unused):
                if args == ('get-state',): return 'device'
                if args == ('shell', 'getconf', 'CLK_TCK'): return '100\n'
                if args[:2] == ('shell', 'getprop'): return 'fixture'
                if args[:2] == ('shell', 'pidof'):
                    return '' if self.missing and args[2].endswith(':inference') else ('102' if args[2].endswith(':inference') else '101')
                if args == ('shell', 'cat', '/proc/uptime'):
                    return f'{10+self.clock.now:.2f} 0.00\n'
                if args[:2] == ('exec-out', 'run-as'):
                    pid = int(args[4].split('/')[2])
                    return raw(pid=pid, process=cpu.resources.ROLES['main' if pid==101 else 'inference'], user=100+int(self.clock.now*50))
                raise AssertionError(args)
        with tempfile.TemporaryDirectory() as temp:
            for missing in (False, True):
                folder = Path(temp) / str(missing)
                clock = Clock()
                Adb.clock, Adb.missing = clock, missing
                args = argparse.Namespace(output=folder, serial='fixture', mode='REMOTE', workload='no-face',
                    notes='synthetic', seconds=5, interval=2, adb=Path('unused'))
                with patch.object(cpu.resources, 'Adb', Adb), patch.object(cpu.time, 'monotonic', clock.monotonic), \
                        patch.object(cpu.time, 'sleep', clock.sleep), contextlib.redirect_stdout(io.StringIO()):
                    code = cpu.capture(args)
                report = json.loads((folder/'capture.json').read_text())
                self.assertEqual(code, int(missing))
                self.assertEqual(report['status'], 'incomplete' if missing else 'recorded')
                self.assertEqual(report['measured_intervals']['main'], 2)
                with (folder/'process-cpu.csv').open(encoding='utf-8-sig', newline='') as s:
                    rows = list(csv.DictReader(s))
                self.assertEqual(rows[0]['cpu_percent'], '')
                self.assertEqual(len(rows), 6)
                if missing:
                    self.assertTrue(all(r['cpu_percent']=='' for r in rows if r['role']=='inference'))
                with self.assertRaises(FileExistsError):
                    cpu.capture(args)


if __name__ == '__main__':
    unittest.main()
