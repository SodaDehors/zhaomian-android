"""Run installed test-only thread benchmark and validate complete paired evidence."""
import argparse
import hashlib
import json
import math
from pathlib import Path
import struct
import subprocess

ASSETS = {
    'models/det_500m.onnx': ('5e4447f50245bbd7966bd6c0fa52938c61474a04ec7def48753668a9d8b4ea3a',640),
    'models/minifasnet_v2.onnx': ('d7b3cd9ba8a7ceb13baa8c4720902e27ca3112eff52f926c08804af6b6eecc7b',80),
    'models/edgeface_xxs.onnx': ('dc674de4cbc77fa0bf9a82d5149558ab8581d82a2cd3bb60f28fd1a5d3ff8a2f',112),
}


def parse_output(raw, exit_code):
    if exit_code != 0:
        raise ValueError('ADB instrumentation command failed')
    # Normal `am instrument -w` can print only the stream JSON. Require the
    # entire JSON document; truncation, extra failure text and partial reports fail.
    report = json.loads(raw)
    if not isinstance(report, dict):
        raise ValueError('Expected a complete report object')
    return report


def validate(report, optimization=False):
    suite = 'fixed-input-graph-benchmark-v1' if optimization else 'fixed-input-thread-benchmark-v1'
    if report['suite'] != suite or type(report['failed']) != int or report['failed'] != 0:
        raise ValueError('Benchmark failed or wrong suite')
    if (report['warmup'], report['iterations'], report['pairs']) != (3,20,3):
        raise ValueError('Unsupported experiment protocol')
    if (report['absolute_tolerance'], report['relative_tolerance']) != (1e-4,1e-4):
        raise ValueError('Unexpected output tolerances')
    if len(report['assets']) != 3 or {a['asset']:a['sha256'] for a in report['assets']} != {k:v[0] for k,v in ASSETS.items()}:
        raise ValueError('Model hashes differ')
    runs = report['runs']
    arms = ('ALL_OPT', 'NO_OPT') if optimization else (1, 2)
    arm_field = 'graph_optimization' if optimization else 'intra_threads'
    expected = [(asset, pair, arm) for asset in ASSETS for pair in (1, 2, 3)
                for arm in (arms if pair % 2 else arms[::-1])]
    if [(r['asset'], r['pair'], r[arm_field]) for r in runs] != expected:
        raise ValueError('Incomplete, duplicate or reordered pairs')
    hashes = {}
    for asset, (_, side) in ASSETS.items():
        digest = hashlib.sha256()
        for i in range(3*side*side):
            pixel = (i*37+17)%256
            digest.update(struct.pack('<f',pixel if side==80 else (pixel-127.5)/128))
        hashes[asset] = digest.hexdigest()
    summary, output_sizes = [], {}
    for r in runs:
        asset, side = r['asset'], ASSETS[r['asset']][1]
        if r['input_sha256_le_f32'] != hashes[asset] or r['input_shape'] != [1,3,side,side]:
            raise ValueError('Input tensor differs')
        if (r['execution'],r['inter_threads'],r['provider']) != ('SEQUENTIAL',1,'CPU/default'):
            raise ValueError('Non-thread settings differ')
        if optimization and r['intra_threads'] != 2:
            raise ValueError('Thread settings differ during graph comparison')
        durations = r['durations_ns']
        if len(durations)!=20 or any(type(v)!=int or v<=0 for v in durations):
            raise ValueError('Invalid raw timing samples')
        for key in ('max_absolute_error','max_tolerance_ratio','block_cpu_ms','block_wall_ns'):
            value = r[key]
            if type(value) not in (int,float) or not math.isfinite(value) or value<0:
                raise ValueError('Invalid numeric evidence')
        if r['max_tolerance_ratio']>1 or r['block_wall_ns']<sum(durations):
            raise ValueError('Parity or timing consistency failed')
        sizes = r['output_sizes']
        if len(sizes)!=(9 if side==640 else 1) or any(type(v)!=int or v<=0 for v in sizes):
            raise ValueError('Invalid model output sizes')
        if asset in output_sizes and output_sizes[asset] != sizes:
            raise ValueError('Output shapes differ across configurations')
        output_sizes[asset] = sizes
        sorted_ns = sorted(durations)
        summary.append({'asset':asset,'pair':r['pair'],'threads':r['intra_threads'],
            'mean_ms':sum(durations)/20e6,'p50_ms':sorted_ns[9]/1e6,'p95_ms':sorted_ns[18]/1e6,
            'block_cpu_ms':r['block_cpu_ms'],'block_wall_ms':r['block_wall_ns']/1e6})
        if optimization:
            summary[-1]['graph_optimization'] = r[arm_field]
    return {'failed':0,'runs':summary,'limits':'Direct synthetic model kernels; no camera/UI or controlled device performance conclusion.'}


def main(args):
    args.output.mkdir(parents=True,exist_ok=False)
    try:
        result = subprocess.run([str(args.adb),'-s',args.serial,'shell','am','instrument','-w','-e','suite','thread-benchmark',
            'com.zhaomian.oslab.test/com.zhaomian.oslab.ModelCheckInstrumentation'],capture_output=True,encoding='utf-8',errors='replace',timeout=300)
        raw = result.stdout+'\n'+result.stderr
        (args.output/'instrumentation.txt').write_text(raw,encoding='utf-8')
        (args.output/'command.json').write_text(json.dumps({'adb_exit_code':result.returncode})+'\n',encoding='utf-8')
        report = parse_output(raw, result.returncode)
        (args.output/'report.json').write_text(json.dumps(report,indent=2)+'\n',encoding='utf-8')
        summary = validate(report)
        (args.output/'summary.json').write_text(json.dumps(summary,indent=2)+'\n',encoding='utf-8')
        print('Validated 18 model/configuration blocks, 360 timed model runs and all output comparisons.')
        return 0
    except (ValueError,KeyError,TypeError,OSError,subprocess.TimeoutExpired) as error:
        (args.output/'failure.json').write_text(json.dumps({'failed':1,'error':str(error)})+'\n',encoding='utf-8')
        print(str(error))
        return 1


if __name__=='__main__':
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--serial',required=True)
    parser.add_argument('--adb',type=Path,default=Path('D:/DevTools/AndroidSDK/platform-tools/adb.exe'))
    parser.add_argument('--output',type=Path,required=True)
    raise SystemExit(main(parser.parse_args()))
