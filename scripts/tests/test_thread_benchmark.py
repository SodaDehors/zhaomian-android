import copy
import hashlib
import json
import importlib.util
from pathlib import Path
import struct
import unittest

spec=importlib.util.spec_from_file_location('thread_benchmark',Path(__file__).resolve().parents[1]/'Test-ThreadBenchmark.py')
bench=importlib.util.module_from_spec(spec)
spec.loader.exec_module(bench)


class ThreadBenchmarkReportTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        runs=[]
        for asset,(_,side) in bench.ASSETS.items():
            digest=hashlib.sha256()
            for i in range(3*side*side):
                p=(i*37+17)%256
                digest.update(struct.pack('<f',p if side==80 else (p-127.5)/128))
            for pair in (1,2,3):
                for threads in ((1,2) if pair%2 else (2,1)):
                    runs.append(dict(asset=asset,pair=pair,intra_threads=threads,input_sha256_le_f32=digest.hexdigest(),
                        input_shape=[1,3,side,side],execution='SEQUENTIAL',inter_threads=1,provider='CPU/default',
                        durations_ns=list(range(1,21)),block_cpu_ms=1,block_wall_ns=1000,
                        output_sizes=[1]*(9 if side==640 else 1),max_absolute_error=0,max_tolerance_ratio=0))
        cls.fixture=dict(suite='fixed-input-thread-benchmark-v1',failed=0,warmup=3,iterations=20,pairs=3,
            absolute_tolerance=1e-4,relative_tolerance=1e-4,
            assets=[dict(asset=k,sha256=v[0]) for k,v in bench.ASSETS.items()],runs=runs)

    def test_complete_pairs_and_nearest_rank_statistics(self):
        result=bench.validate(self.fixture)
        self.assertEqual(len(result['runs']),18)
        self.assertEqual(result['runs'][0]['p50_ms'],10/1e6)
        self.assertEqual(result['runs'][0]['p95_ms'],19/1e6)

    def test_stream_only_output_accepts_complete_json_and_rejects_failure_or_truncation(self):
        raw=json.dumps(self.fixture)
        self.assertEqual(bench.parse_output(raw,0)['failed'],0)
        for text,code in ((raw,1),(raw[:-2],0),(raw+'\nINSTRUMENTATION_FAILED',0),('[]',0)):
            with self.assertRaises(ValueError):bench.parse_output(text,code)

    def test_missing_duplicate_or_failed_protocol_rejected(self):
        for modify in (lambda r:r.update(failed=1),lambda r:r.update(failed=False),
                lambda r:r['runs'].pop(),lambda r:r['runs'].__setitem__(1,copy.deepcopy(r['runs'][0]))):
            r=copy.deepcopy(self.fixture);modify(r)
            with self.assertRaises(ValueError): bench.validate(r)

    def test_corrupt_input_parity_and_timing_not_reported_as_success(self):
        for key,value in (('input_sha256_le_f32','wrong'),('durations_ns',[0]*20),
                ('max_tolerance_ratio',1.01),('block_cpu_ms',float('nan')),('block_wall_ns',1),
                ('execution','PARALLEL'),('output_sizes',[0]*9)):
            r=copy.deepcopy(self.fixture);r['runs'][0][key]=value
            with self.subTest(key=key),self.assertRaises(ValueError): bench.validate(r)


if __name__=='__main__': unittest.main()
