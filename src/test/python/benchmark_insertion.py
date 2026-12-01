"""Paired packing-only replay with frozen NFP files; never overwrite prior results."""
import argparse,concurrent.futures,csv,hashlib,json,subprocess,time
from pathlib import Path

from packing_report import packing_report_path

ROOT=Path.cwd()
parser=argparse.ArgumentParser(description=__doc__)
parser.add_argument('--output',type=Path,default=Path('data/verification/insertion-20261103'))
parser.add_argument('--before-jar',type=Path,default=Path('tmp/insertion-20261103/before.jar'))
parser.add_argument('--after-jar',type=Path,default=Path('tmp/insertion-20261103/after.jar'))
parser.add_argument('--seconds',type=int,default=600)
parser.add_argument('--workers',type=int,default=4)
parser.add_argument('--java',default='D:/java/jdk17/bin/java.exe')
parser.add_argument('--families',nargs='+',choices=['industrial','ALClass'],default=['industrial','ALClass'])
args=parser.parse_args()
if args.seconds<=0 or args.workers<1:parser.error('Positive time limit and worker count required')
OUT=args.output.resolve()
BEFORE=args.before_jar.resolve()
AFTER=args.after_jar.resolve()
SOURCE=ROOT/'src/test/java/org/example/beamsearch/application/PackingReplay.java'
SECONDS=args.seconds
WORKERS=args.workers
JAVA=args.java
rows=[]
jobs=[]
for source in sorted((ROOT/'data/inputData').glob('*.json')):
    name=source.stem
    nfp=ROOT/'data/verification/nfp-large-20261103/forced-legacy-final-verified'/name/'nfp'/f'{name}.txt'
    jobs.append(('industrial',name,source,nfp))
for index in [6,7,9,10,11,12,1,2,3,4,5,8]:
    name=f'class{index}'
    source=ROOT/'data/ALClass'/f'{name}.json'
    nfp=ROOT/'data/verification/nfp-large-20261103/alclass-comparison-final'/name/'LARGE_SCALE/nfp'/f'{name}.txt'
    jobs.append(('ALClass',name,source,nfp))
# The same frozen-input replay can isolate an industrial-only allocation study.
jobs=[job for job in jobs if job[0] in args.families]
protocol=dict(packing_seconds=SECONDS,max_heap='2g',workers=WORKERS,
    jvm_flags=['-XX:ActiveProcessorCount=1','-XX:+UseSerialGC','-Dfile.encoding=UTF-8'],
    scope='Packing-only; fixed original inputs and fixed NFP outputs. No NFP recomputation.',
    before_jar_sha256=hashlib.sha256(BEFORE.read_bytes()).hexdigest(),
    note='Non-exclusive machine, single run; each case executes before then after in fresh JVMs.',cases=[])
for family,name,source,nfp in jobs:
    protocol['cases'].append(dict(family=family,case=name,input_sha256=hashlib.sha256(source.read_bytes()).hexdigest(),
        nfp_sha256=hashlib.sha256(nfp.read_bytes()).hexdigest()))
if (OUT/'protocol.json').exists():raise ValueError('Use a new output folder')
OUT.mkdir(parents=True,exist_ok=True)
(OUT/'protocol.json').write_text(json.dumps(protocol,indent=2),encoding='utf-8')

def execute(job):
    family,name,source,nfp=job
    answer=[]
    for version,jar in [('before',BEFORE),('after',AFTER)]:
        # Compilation proceeds while the first reference cases run.
        wait_start=time.monotonic()
        while not jar.exists():
            if time.monotonic()-wait_start>1800:raise TimeoutError('Candidate build missing')
            time.sleep(1)
        folder=OUT/family/name/version
        folder.mkdir(parents=True)
        cmd=[JAVA,'-Xmx2g','-XX:ActiveProcessorCount=1','-XX:+UseSerialGC','-Dfile.encoding=UTF-8',
            '-cp',str(jar),str(SOURCE),str(nfp),str(source),str(folder),str(SECONDS*1000)]
        started=time.monotonic();status='finished'
        with (folder/'console.log').open('w',encoding='utf-8') as log:
            child=subprocess.Popen(cmd,stdout=log,stderr=log)
            (folder/'pid.txt').write_text(str(child.pid))
            try:code=child.wait(timeout=SECONDS+60)
            except subprocess.TimeoutExpired:
                child.kill();child.wait();status='external_timeout';code=None
        file=packing_report_path(folder / 'packing' / name)
        report=json.loads(file.read_text(encoding='utf-8')) if file.exists() else {}
        complete=report.get('complete',False)
        valid=report.get('verification',{}).get('passed',False)
        row=dict(family=family,case=name,version=version,status=status if code==0 else f'{status}:exit={code}',
            wall_seconds=round(time.monotonic()-started,3),complete=complete,valid=valid,
            Np=report.get('priorityBoardCount') if complete and valid else None,
            Nb=report.get('boardCount') if complete and valid else None,
            unplaced=report.get('unplacedWorkpieceCount'),timeout_stage=report.get('timeoutStage'),
            timing_seconds=report.get('timingSeconds'),insertion=report.get('insertionMonitoring'),
            jar_sha256=hashlib.sha256(jar.read_bytes()).hexdigest())
        (folder/'measurement.json').write_text(json.dumps(row,indent=2),encoding='utf-8')
        print(json.dumps(row),flush=True);answer.append(row)
    return answer

with concurrent.futures.ThreadPoolExecutor(max_workers=WORKERS) as pool:
    for completed in concurrent.futures.as_completed([pool.submit(execute,job) for job in jobs]):
        rows.extend(completed.result())
        (OUT/'measurements.json').write_text(json.dumps(rows,indent=2),encoding='utf-8')
(OUT/'complete.json').write_text(json.dumps(dict(runs=len(rows),finished=True)),encoding='utf-8')
