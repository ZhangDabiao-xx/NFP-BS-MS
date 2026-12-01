"""Audit repeated priority-stop runs and compare them with both replay controls and historical results."""
import argparse,collections,csv,hashlib,json,pathlib,statistics

from packing_report import packing_report_path
parser=argparse.ArgumentParser(description=__doc__)
parser.add_argument('directory',type=pathlib.Path)
parser.add_argument('--partial',action='store_true')
args=parser.parse_args();root=args.directory;protocol=json.loads((root/'protocol.json').read_text())
def digest(path):return hashlib.sha256(path.read_bytes()).hexdigest()
def readcsv(path):
    with path.open(encoding='utf-8-sig') as stream:return list(csv.DictReader(stream,skipinitialspace=True))
def audit(folder,material):
    errors=[];report=json.loads(packing_report_path(folder).read_text())
    definitions={};expected=collections.Counter()
    for item in readcsv(material/'workpiece'):definitions[item['UPI']]=item;expected[item['UPI']]+=int(item['Qty'])
    plate=readcsv(material/'material.csv')[0];bw=int(float(plate['Length'])*10);bh=int(float(plate['Width'])*10)
    boards=collections.defaultdict(list);seen=collections.Counter();priority=set()
    for p in readcsv(folder/'optimized.csv'):
        identity=p['UPI'];seen[identity]+=1;original=definitions.get(identity)
        if original is None:errors.append('unknown ID');continue
        if p['Color']!=original['Color']:errors.append('priority mismatch')
        l=int(float(p['L'])*10);w=int(float(p['W'])*10);rotation=int(p['R'])
        if rotation not in (0,90) or (original['Rotatable']=='1' and rotation!=0):errors.append('illegal direction')
        if abs(float(p['L'])-float(original['Length']))>1e-6 or abs(float(p['W'])-float(original['Width']))>1e-6:errors.append('changed dimensions')
        if rotation==90:l,w=w,l
        x=int(p['X']);y=int(p['Y']);b=int(p['BoardNo'])
        if x<0 or y<0 or x+l>bw or y+w>bh:errors.append('out of bounds')
        if any(x<c and a<x+l and y<d and z<y+w for a,z,c,d in boards[b]):errors.append('overlap')
        boards[b].append((x,y,x+l,y+w))
        if original['Color']=='1':priority.add(b)
    if any(seen[k]>expected[k] for k in seen):errors.append('extra items')
    if report['complete'] and seen!=expected:errors.append('missing items')
    if sum(expected.values())-sum(seen.values())!=report['unplacedWorkpieceCount']:errors.append('unplaced count mismatch')
    if len(boards)!=report['boardCount']:errors.append('board count mismatch')
    if priority!=set(range(1,report['priorityBoardCount']+1)):errors.append('priority board order')
    result=dict(passed=not errors,errors=dict(collections.Counter(errors)),placed=sum(seen.values()),
        coordinate_convention='Existing solver int(mm*10) truncation; not original polygon full-precision clearance')
    return result,report
reference=root/'reference'
if not reference.exists():reference=pathlib.Path('data/irrectangle2/300/test1_300s/Packing')
references={}
for entry in protocol['cases']:
    name=entry['case']
    for key,sha in [('input','input_sha256'),('nfp','nfp_sha256')]:
        if digest(pathlib.Path(entry[key]))!=entry[sha]:raise ValueError('Frozen source changed: '+name)
    result,report=audit(reference/name,reference/'material'/name)
    # Historical directories stay read-only; audit results are saved in the experiment directory.
    references[name]=dict(audit=result,report=entry['reference_report'])
(root/'reference-audits.json').write_text(json.dumps(references,indent=2),encoding='utf-8')
rows=[]
for file in sorted(root.glob('r*/*/*/measurement.json')):
    row=json.loads(file.read_text());folder=file.parent;name=row['case']
    result,report=audit(folder,folder.parent/'material'/name)
    entry=next(e for e in protocol['cases'] if e['case']==name)
    provenance=json.loads((folder/'stage-inputs.json').read_text())
    if not provenance['nfpReused'] or provenance['caseSha256']!=entry['input_sha256'] or provenance['nfpSha256']!=entry['nfp_sha256']:
        result['passed']=False;result['errors']['provenance mismatch']=1
    if provenance['workpieceSha256']!=entry['reference_stage']['workpieceSha256'] or provenance['materialSha256']!=entry['reference_stage']['materialSha256']:
        result['passed']=False;result['errors']['bridge input mismatch']=1
    if report['timingSeconds']['globalPackingLimit']!=protocol['seconds'] or report['timingSeconds']['nfpStitching']!=0:
        result['passed']=False;result['errors']['budget/NFP mismatch']=1
    if row['version']=='after':
        p=report['repackMonitoring']['priority'];o=report['repackMonitoring']['ordinary']
        if not p.get('priorityBatchStopping') or o.get('priorityBatchStopping'):
            result['passed']=False;result['errors']['priority policy leaked or missing']=1
        if p['stopReason']=='priority_no_gain_batches' and (p['priorityNoGainBatches']<3 or p['priorityDistinctDonors']<min(3,p['boardCountAfter'])
                or (p['boardCountAfter']>=4 and p['tripleRepackAttempts']==0)):
            result['passed']=False;result['errors']['early stop without exploration']=1
    row['audit']=result;(folder/'independent-audit.json').write_text(json.dumps(result,indent=2));rows.append(row)
expected=protocol['expected_runs']
if not args.partial and len(rows)!=expected:parser.error(f'Expected {expected} runs, found {len(rows)}')
def feasible(row):return row['complete'] and row['valid'] and row['audit']['passed'] and row['exit_code']==0
def objective(row):return (row['Np'],row['Nb']) if feasible(row) else None
summary=dict(runs=len(rows),expected_runs=expected,finished=len(rows)==expected,audits_passed=sum(r['audit']['passed'] for r in rows),
    historical_audits_passed=sum(v['audit']['passed'] for v in references.values()),cases={},pairs=[])
lines=['# 优先优化短批次停止：testData对照','',f"状态：{'完成' if summary['finished'] else '进行中'}，{len(rows)}/{expected}次运行；独立审查通过{summary['audits_passed']}次。",'',
    f"两个版本均采用{protocol['seconds']}秒排样预算，复用历史结果记录的同一NFP，初排每板1秒；每个新JVM使用2GiB堆、一个活动处理器和Serial GC。各案例重复{protocol['rounds']}次，重复轮次交替先后顺序。内部随机种子维持1，不修改普通优化、纯矩形、NFP或下界配额。", '',
    '历史结果为用户指定目录的单次记录，NFP耗时剔除后比较totalPacking；其机器负载/JVM堆等条件未完全记录，因此与历史时间的差别只作参考。新跑的before/after才是本轮配对对照。', '',
    '| 案例 | 历史(Np,Nb) | 历史排样(s) | 修改前目标分布 | 修改后目标分布 | 前/后完整合法次数 |', '| --- | ---: | ---: | --- | --- | ---: |']
for entry in protocol['cases']:
    name=entry['case'];old=[r for r in rows if r['case']==name and r['version']=='before'];new=[r for r in rows if r['case']==name and r['version']=='after']
    case={};history=entry['reference_report']
    def distribution(values):
        return ', '.join(f'({a},{b})×{n}' for (a,b),n in sorted(collections.Counter(objective(v) for v in values if feasible(v)).items())) or '—'
    for version,values in [('before',old),('after',new)]:
        case[version]=dict(runs=len(values),complete=sum(feasible(r) for r in values),objectives=distribution(values))
        if values:
            case[version]['median_seconds']={k:statistics.median(r['timing'][k] for r in values) for k in ['priorityOptimize','ordinaryInsertion','ordinarySolve','ordinaryOptimize','totalPacking']}
            case[version]['packing_range_seconds']=[min(r['timing']['totalPacking'] for r in values),max(r['timing']['totalPacking'] for r in values)]
    case['historical_objective']=[history['priorityBoardCount'],history['boardCount']];case['historical_packing_seconds']=history['timingSeconds']['totalPacking']
    summary['cases'][name]=case
    lines.append(f"| {name} | ({history['priorityBoardCount']},{history['boardCount']}) | {history['timingSeconds']['totalPacking']:.3f} | {distribution(old)} | {distribution(new)} | {case['before']['complete']}/{len(old)} → {case['after']['complete']}/{len(new)} |")
    for repeat in range(1,protocol['rounds']+1):
        a=next((r for r in old if r['repeat']==repeat),None);b=next((r for r in new if r['repeat']==repeat),None)
        if not a or not b:continue
        decision='incomplete_pair'
        if feasible(a) and feasible(b):decision='improved' if objective(b)<objective(a) else 'worse' if objective(b)>objective(a) else 'same'
        elif feasible(b):decision='new_complete'
        elif feasible(a):decision='lost_complete'
        summary['pairs'].append(dict(case=name,repeat=repeat,decision=decision,before=a,after=b))
lines+=['','| 案例 | 优先优化中位数 前→后(s) | 插入中位数 前→后(s) | 普通优化中位数 前→后(s) | 总排样中位数 前→后(s) | 总时间变化 |', '| --- | ---: | ---: | ---: | ---: | ---: |']
for name,case in summary['cases'].items():
    a=case['before'].get('median_seconds');b=case['after'].get('median_seconds')
    if not a or not b:continue
    reduction=(1-b['totalPacking']/a['totalPacking'])*100;case['median_packing_reduction_percent']=reduction
    cells=[f"{a[k]:.3f} → {b[k]:.3f}" for k in ['priorityOptimize','ordinaryInsertion','ordinaryOptimize','totalPacking']]
    change=f'减少{reduction:.2f}%' if reduction>=0 else f'增加{-reduction:.2f}%'
    lines.append('| '+name+' | '+' | '.join(cells)+f' | {change} |')
summary['paired_decisions']=dict(collections.Counter(p['decision'] for p in summary['pairs']))
lines+=['',f"配对主目标分类：{summary['paired_decisions']}。先比较完整性，再按(Np,Nb)字典序比较；较小的部分布局不作为完整解改进。",'',
    '| 案例/重复 | 前(Np,Nb) | 后(Np,Nb) | 优先停止原因 | 无收益批次 | 已试探移出板 |', '| --- | ---: | ---: | --- | ---: | ---: |']
for pair in summary['pairs']:
    p=pair['after']['repack']['priority'];lines.append(f"| {pair['case']}/{pair['repeat']} | {objective(pair['before'])} | {objective(pair['after'])} | {p['stopReason']} | {p.get('priorityNoGainBatches','—')} | {p.get('priorityDistinctDonors','—')} |")
if (root/'tests.json').exists():
    t=json.loads((root/'tests.json').read_text());lines+=['',f"代码测试{t['tests']}项，失败{t['failures']}，错误{t['errors']}。"]
if (root/'runtime-default.json').exists():
    summary['delivery']=json.loads((root/'runtime-default.json').read_text())
    lines+=['', '交付状态：ENABLE_PRIORITY_BATCH_STOP=false，新加的优先批次停止默认关闭，保留为可显式开启的实验项；上一轮混排提前大邻域策略继续启用。'
        '本轮after结果来自冻结的开启版after.jar，非当前默认关闭版；runtime-default.json区分两份JAR哈希。', '',
        '本轮结果显示明显加速，但没有主目标改善，并出现退化，因此不把这组3批参数作为默认质量改进。普通件、纯矩形、初排1秒、NFP和优先时间配额保持原逻辑。']
lines+=['','几何审查采用当前程序int(毫米×10)截断精度，另核对ID/数量、方向、板材顺序和输入哈希；不等同于原始多边形全精度间隙证明。', '',
    f"每版本每例{protocol['rounds']}次只用于初步评估波动，不构成统计显著性结论。无收益停止可能放弃稍后减板的机会，应同时检查板数分布、最好/最差结果和时间，不以单次最快结果代表总体性能。"]
(root/'summary.json').write_text(json.dumps(summary,indent=2),encoding='utf-8');(root/'report.md').write_text('\n'.join(lines)+'\n',encoding='utf-8')
with (root/'comparison.csv').open('w',newline='',encoding='utf-8-sig') as stream:
    fields=['case','repeat','decision','before_Np','before_Nb','after_Np','after_Nb','before_priority_seconds','after_priority_seconds','before_total_seconds','after_total_seconds','after_stop_reason','after_no_gain_batches','before_equivalent','after_equivalent']
    writer=csv.DictWriter(stream,fieldnames=fields);writer.writeheader()
    for p in summary['pairs']:
        a,b=p['before'],p['after'];writer.writerow(dict(case=p['case'],repeat=p['repeat'],decision=p['decision'],before_Np=a['Np'],before_Nb=a['Nb'],after_Np=b['Np'],after_Nb=b['Nb'],
            before_priority_seconds=a['timing']['priorityOptimize'],after_priority_seconds=b['timing']['priorityOptimize'],before_total_seconds=a['timing']['totalPacking'],after_total_seconds=b['timing']['totalPacking'],
            after_stop_reason=b['repack']['priority']['stopReason'],after_no_gain_batches=b['repack']['priority'].get('priorityNoGainBatches'),
            before_equivalent=a.get('equivalent'),after_equivalent=b.get('equivalent')))
print(json.dumps({k:v for k,v in summary.items() if k!='pairs'},indent=2))
