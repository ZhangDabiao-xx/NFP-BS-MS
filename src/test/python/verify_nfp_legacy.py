"""Compare forced legacy block files with a frozen, pre-edit SHA-256 manifest.

The reference manifest must already exist; this command never regenerates it.
Input files are also checked against the pre-edit input/source manifest.
"""
import argparse
import hashlib
import json
from pathlib import Path
import subprocess
import time

parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument('--java', required=True)
parser.add_argument('--jar', type=Path, required=True)
parser.add_argument('--reference', type=Path, default=Path('data/verification/nfp-large-20261103'))
parser.add_argument('--output', type=Path, default=Path('data/verification/nfp-large-20261103/forced-legacy-final'))
args = parser.parse_args()
root = Path.cwd()
before = json.loads((args.reference / 'before-summary.json').read_text())
hashes = json.loads((args.reference / 'before-source-input-hashes.json').read_text())
hashes = {key.replace('\\', '/'): value for key, value in hashes.items()}
if len(before) != 12 or any(row['status'] != 'completed' for row in before):
    parser.error('A complete frozen twelve-case reference is required')
if args.output.exists():
    parser.error('Use a fresh output directory')
args.output.mkdir(parents=True)
rows = []
for expected in before:
    name = expected['case']
    source = Path('data/inputData') / f'{name}.json'
    digest = hashlib.sha256(source.read_bytes()).hexdigest()
    if digest != hashes[source.as_posix()]:
        raise ValueError(f'Input changed since snapshot: {name}')
    destination = (args.output / name).resolve()
    destination.mkdir()
    started = time.monotonic()
    with (destination / 'console.log').open('w', encoding='utf-8') as log:
        process = subprocess.Popen([args.java, '-Xmx2g', '-cp', str(args.jar.resolve()),
            'org.example.nfp.NfpBenchmarkApplication', 'LEGACY', str(source.resolve()),
            str(destination), '0', '0'], stdout=log, stderr=log)
        try:
            code = process.wait(timeout=900)
            status = 'completed' if code == 0 else 'failed'
        except subprocess.TimeoutExpired:
            process.kill()
            process.wait()
            status = 'external_timeout'
    block = destination / 'nfp' / f'{name}.txt'
    actual = hashlib.sha256(block.read_bytes()).hexdigest() if block.exists() else None
    rows.append(dict(case=name, status=status, before_sha256=expected['sha256'],
        after_sha256=actual, identical=actual is not None and actual == expected['sha256'],
        wall_seconds=time.monotonic() - started))
    result = dict(jar_sha256=hashlib.sha256(args.jar.read_bytes()).hexdigest(), cases=rows,
        complete=len(rows) == 12, all_identical=len(rows) == 12 and all(row['identical'] for row in rows))
    (args.output / 'equivalence.json').write_text(json.dumps(result, indent=2), encoding='utf-8')
    print(json.dumps(rows[-1]), flush=True)
if not result['all_identical']:
    raise SystemExit(1)
