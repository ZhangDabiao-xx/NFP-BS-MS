"""ALClass paired experiment; time-limited/invalid layouts never get objective values.

Run from the repository root. Each route uses a fresh JVM and separate output paths.
The full run can take an hour; budgets and concurrency are explicit arguments.
"""
import argparse,concurrent.futures,csv,hashlib,json,os,shutil,subprocess,time
from pathlib import Path

parser=argparse.ArgumentParser(description=__doc__)
parser.add_argument('--jar',type=Path,default=Path('target/JsonShapeVisualizer-1.0-SNAPSHOT.jar'))
parser.add_argument('--output',type=Path,default=Path('data/verification/nfp-large-20261103/alclass-comparison-final'))
parser.add_argument('--java',default=str(Path(os.environ.get('JAVA_HOME',''))/'bin/java.exe') if os.environ.get('JAVA_HOME') else shutil.which('java'))
parser.add_argument('--nfp-seconds',type=float,default=60)
parser.add_argument('--packing-seconds',type=float,default=600)
parser.add_argument('--workers',type=int,default=2)
args=parser.parse_args()
if not args.java or args.nfp_seconds<=0 or args.packing_seconds<=0 or args.workers<1:
 parser.error('Java, positive budgets and at least one worker are required')
ROOT=Path.cwd();OUT=args.output.resolve();JAR=args.jar.resolve()
NFP_SECONDS=args.nfp_seconds;PACKING_SECONDS=args.packing_seconds;WORKERS=args.workers
if (OUT/'protocol.json').exists():parser.error('Use a fresh output directory to preserve previous measurements')
OUT.mkdir(parents=True,exist_ok=True)
protocol=dict(nfp_seconds=NFP_SECONDS,packing_seconds=PACKING_SECONDS,max_heap='2g',
              jvm_flags=['-XX:ActiveProcessorCount=1','-XX:+UseSerialGC'],concurrent_workers=WORKERS,
              concurrency_note=f'{WORKERS} independent cases may run concurrently; each paired route runs sequentially in fresh processes.',
              heap_metric='20ms sampled used Java heap; incomplete runs retain last heartbeat lower bound',
              cache_metric='entry count for both routes; conservative capacity estimate only for LARGE_SCALE',
              timeout_note='Both routes check the NFP budget between geometry operations; 8s external watchdog grace is only failure containment. New route falls back to singles, old route has no complete output on timeout.',
              jar_sha256=hashlib.sha256(JAR.read_bytes()).hexdigest(),runs=[])
for i in range(1,13):
 path=ROOT/'data/ALClass'/f'class{i}.json'
 protocol['runs'].append(dict(case=f'class{i}',input_sha256=hashlib.sha256(path.read_bytes()).hexdigest()))
(OUT/'protocol.json').write_text(json.dumps(protocol,indent=2),encoding='utf-8')

def load(path):
 try:return json.loads(path.read_text(encoding='utf-8'))
 except (FileNotFoundError,json.JSONDecodeError):return {}

def run_case(index):
 rows=[]
 # Alternate pair order to avoid always giving one route the same order position.
 modes=['LARGE_SCALE','LEGACY'] if index%2 else ['LEGACY','LARGE_SCALE']
 for mode in modes:
  case=f'class{index}';folder=OUT/case/mode;folder.mkdir(parents=True,exist_ok=True)
  started=time.monotonic();status=None;phase='NFP'
  cmd=[args.java,'-Xmx2g','-XX:ActiveProcessorCount=1','-XX:+UseSerialGC',
       '-cp',str(JAR),'org.example.nfp.NfpBenchmarkApplication',mode,
       str(ROOT/'data/ALClass'/f'{case}.json'),str(folder),str(NFP_SECONDS),str(PACKING_SECONDS)]
  with (folder/'console.log').open('w',encoding='utf-8') as log:
   p=subprocess.Popen(cmd,stdout=log,stderr=log)
   while p.poll() is None:
    try:phase=(folder/'phase.txt').read_text().strip()
    except FileNotFoundError:pass
    elapsed=time.monotonic()-started
    if phase=='NFP' and elapsed>NFP_SECONDS+8:
     status='nfp_external_timeout';p.kill();break
    if elapsed>NFP_SECONDS+PACKING_SECONDS+25:
     status='worker_external_timeout';p.kill();break
    time.sleep(.2)
   code=p.wait()
  if status is None:
   status='completed' if code==0 else 'failed'
   if code==0 and (folder/'phase.txt').read_text().strip()=='NFP_TIMEOUT':status='nfp_time_limit_reached'
   if code!=0 and 'OutOfMemoryError' in (folder/'console.log').read_text(encoding='utf-8',errors='replace'):
    status='out_of_memory'
  metric=load(folder/'nfp'/f'{case}.nfp-report.json')
  partial=not bool(metric)
  if partial:metric=load(folder/'nfp-progress.json')
  quality=load(folder/'result.json')
  row=dict(case=case,route=mode,status=status,wall_seconds=round(time.monotonic()-started,3),
      nfp_seconds=metric.get('elapsedSeconds'),measurement_incomplete=partial,
      sampled_peak_heap_mib=(metric.get('sampledPeakHeapBytes',0)/1048576 if metric else None),
      peak_cache_entries=metric.get('peakCacheEntries'),peak_cache_estimated_bytes=metric.get('peakCacheEstimatedBytes'),
      cache_hits=metric.get('cacheHits'),cache_misses=metric.get('cacheMisses'),
      nfp_calls=metric.get('primitiveNfpCalls'),nfp_stop=status if partial else metric.get('stopReason'),
      nfp_validated=metric.get('coverageAndGeometryValidated'),
      packing_seconds=quality.get('packingSeconds'),complete=quality.get('complete'),
      packing_timed_out=quality.get('packingTimedOut'),Np=quality.get('Np'),Nb=quality.get('Nb'),
      unplaced=quality.get('unplaced'))
  (folder/'measurement.json').write_text(json.dumps(row,indent=2),encoding='utf-8')
  print(json.dumps(row),flush=True);rows.append(row)
 return rows

all_rows=[]
with concurrent.futures.ThreadPoolExecutor(max_workers=WORKERS) as pool:
 futures=[pool.submit(run_case,index) for index in range(1,13)]
 for future in concurrent.futures.as_completed(futures):
  all_rows.extend(future.result());all_rows.sort(key=lambda r:(int(r['case'][5:]),r['route']))
  with (OUT/'comparison.csv').open('w',encoding='utf-8-sig',newline='') as f:
   writer=csv.DictWriter(f,fieldnames=list(all_rows[0]));writer.writeheader();writer.writerows(all_rows)
(OUT/'complete.json').write_text(json.dumps(dict(runs=len(all_rows),finished=True),indent=2),encoding='utf-8')
