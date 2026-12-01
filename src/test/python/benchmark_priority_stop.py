"""Repeated 300-second mixed-only comparisons using the user's frozen NFP and historical outputs."""
import argparse,concurrent.futures,hashlib,json,pathlib,subprocess,time

from packing_report import packing_report_path

parser=argparse.ArgumentParser(description=__doc__)
parser.add_argument('--output',type=pathlib.Path,required=True)
parser.add_argument('--before-jar',type=pathlib.Path,required=True)
parser.add_argument('--after-jar',type=pathlib.Path,required=True)
parser.add_argument('--rounds',type=int,default=3)
parser.add_argument('--workers',type=int,default=3)
parser.add_argument('--seconds',type=int,default=300)
args=parser.parse_args()
if min(args.rounds,args.workers,args.seconds)<=0:parser.error('Positive rounds, workers and seconds required')
root=pathlib.Path.cwd();out=args.output.resolve();before=args.before_jar.resolve();after=args.after_jar.resolve()
if out.exists():raise ValueError('Use a fresh output directory')
reference=root/'data/irrectangle2/300/test1_300s/Packing'
def digest(path):return hashlib.sha256(path.read_bytes()).hexdigest()
cases=[]
for source in sorted((root/'data/testData').glob('*.json')):
    name=source.stem;stage=json.loads((reference/name/'stage-inputs.json').read_text())
    nfp=pathlib.Path(stage['nfpFile']);report=json.loads(packing_report_path(reference / name).read_text())
    if digest(source)!=stage['caseSha256'] or digest(nfp)!=stage['nfpSha256']:raise ValueError('Frozen source mismatch: '+name)
    cases.append(dict(case=name,input=str(source),nfp=str(nfp),input_sha256=digest(source),nfp_sha256=digest(nfp),
        reference_report=report,reference_stage=stage))
if len(cases)!=3:raise ValueError('Expected exactly three testData cases')
out.mkdir(parents=True)
protocol=dict(seconds=args.seconds,rounds=args.rounds,workers=args.workers,expected_runs=2*args.rounds*len(cases),
    before_sha256=digest(before),cases=cases,jvm_flags=['-Xmx2g','-XX:ActiveProcessorCount=1','-XX:+UseSerialGC','-Dfile.encoding=UTF-8'],
    note='Fresh JVM per run; fixed internal seed 1; alternate before/after order by repeat. Non-exclusive machine. Historical outputs are a separate reference, with NFP time excluded from comparisons.')
(out/'protocol.json').write_text(json.dumps(protocol,indent=2),encoding='utf-8')
def run_pair(job):
    repeat,entry=job;name=entry['case'];rows=[]
    order=[('before',before),('after',after)] if repeat%2 else [('after',after),('before',before)]
    for version,jar in order:
        waiting=time.monotonic()
        while not jar.exists():
            if time.monotonic()-waiting>1200:raise TimeoutError('Candidate build not ready')
            time.sleep(1)
        directory=out/f'r{repeat:02d}'/version;directory.mkdir(parents=True,exist_ok=True)
        cmd=['D:/java/jdk17/bin/java.exe',*protocol['jvm_flags'],'-cp',str(jar),
            'org.example.application.MixedPackingOnlyApplication',entry['input'],entry['nfp'],str(directory),str(args.seconds)]
        started=time.monotonic();status='finished'
        with (directory/f'{name}-console.log').open('w',encoding='utf-8') as stream:
            child=subprocess.Popen(cmd,stdout=stream,stderr=stream)
            try:code=child.wait(timeout=args.seconds+60)
            except subprocess.TimeoutExpired:child.kill();child.wait();code=None;status='external_timeout'
        folder=directory/name;folder.mkdir(parents=True,exist_ok=True)
        file=packing_report_path(folder);report=json.loads(file.read_text()) if file.exists() else {}
        old_schema=report.get('schemaVersion','1.0').startswith('1.')
        average=report.get('actualAverageUtilization')
        row=dict(case=name,repeat=repeat,version=version,status=status,exit_code=code,wall_seconds=round(time.monotonic()-started,3),
            jar_sha256=digest(jar),complete=report.get('complete',False),valid=report.get('verification',{}).get('passed',False),
            Np=report.get('priorityBoardCount'),Nb=report.get('boardCount'),unplaced=report.get('unplacedWorkpieceCount'),
            timing=report.get('timingSeconds',{}),repack=report.get('repackMonitoring',{}),
            equivalent=report.get('equivalentContainerCount'),U_act=report.get('U_act',None if old_schema else average),
            U_eq=report.get('U_eq',report.get('equivalentAverageUtilization',average if old_schema else None)))
        (folder/'measurement.json').write_text(json.dumps(row,indent=2),encoding='utf-8');print(json.dumps(row),flush=True);rows.append(row)
        if code!=0:raise RuntimeError(f'Run failed: {name}/{repeat}/{version}; see console log')
    return rows
jobs=[(repeat,entry) for repeat in range(1,args.rounds+1) for entry in cases];all_rows=[]
with concurrent.futures.ThreadPoolExecutor(max_workers=args.workers) as pool:
    for future in concurrent.futures.as_completed([pool.submit(run_pair,job) for job in jobs]):
        all_rows.extend(future.result());(out/'measurements.json').write_text(json.dumps(all_rows,indent=2),encoding='utf-8')
(out/'complete.json').write_text(json.dumps(dict(finished=True,runs=len(all_rows))),encoding='utf-8')
