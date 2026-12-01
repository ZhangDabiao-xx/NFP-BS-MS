"""Compare packing replays and independently audit the exported rectangles and IDs."""
import argparse,collections,csv,hashlib,json
from pathlib import Path

from packing_report import packing_report_path

parser=argparse.ArgumentParser(description=__doc__)
parser.add_argument('directory',type=Path)
parser.add_argument('--allow-partial',action='store_true')
parser.add_argument('--comparison',choices=['insertion','allocation'],default='insertion')
args=parser.parse_args()
root=args.directory
protocol=json.loads((root/'protocol.json').read_text(encoding='utf-8'))
expected_runs=2*len(protocol['cases'])
for entry in protocol['cases']:
    family=entry['family'];case=entry['case']
    source=Path('data/inputData' if family=='industrial' else 'data/ALClass')/f'{case}.json'
    nfp=(Path('data/verification/nfp-large-20261103/forced-legacy-final-verified')/case/'nfp'/f'{case}.txt'
         if family=='industrial' else Path('data/verification/nfp-large-20261103/alclass-comparison-final')/case/'LARGE_SCALE/nfp'/f'{case}.txt')
    if hashlib.sha256(source.read_bytes()).hexdigest()!=entry['input_sha256'] or hashlib.sha256(nfp.read_bytes()).hexdigest()!=entry['nfp_sha256']:
        raise ValueError(f'Frozen input changed: {family}/{case}')
measurements=[]
for file in root.glob('*/*/*/measurement.json'):
    row=json.loads(file.read_text(encoding='utf-8'))
    case=row['case'];folder=file.parent
    source=folder/'material'/case/'workpiece'
    layout=folder/'packing'/case/'optimized.csv'
    if not source.exists() or not layout.exists():
        row['independentAudit']={'passed':False,'reason':'missing export'}
        measurements.append(row);continue
    with source.open(encoding='utf-8') as stream:items=list(csv.DictReader(stream,skipinitialspace=True))
    expected=collections.Counter()
    item_map={}
    for item in items:
        expected[item['UPI']]+=int(item['Qty'])
        item_map[item['UPI']]=item
    with (folder/'material'/case/'material.csv').open(encoding='utf-8') as stream:
        plate=next(csv.DictReader(stream,skipinitialspace=True))
    bw=int(float(plate['Length'])*10);bh=int(float(plate['Width'])*10)
    boards=collections.defaultdict(list);seen=collections.Counter();errors=[];priority_boards=set();ordinary_by_board=collections.Counter()
    with layout.open(encoding='utf-8') as stream:
        for placement in csv.DictReader(stream,skipinitialspace=True):
            identity=placement['UPI'];seen[identity]+=1
            original=item_map.get(identity)
            if original is None:errors.append('unknown ID');continue
            if placement['Color']!=original['Color']:errors.append('priority mismatch')
            length=int(float(placement['L'])*10);width=int(float(placement['W'])*10)
            rotation=int(placement['R'])
            if rotation not in (0,90) or (original['Rotatable']=='1' and rotation!=0):errors.append('illegal rotation')
            if abs(float(placement['L'])-float(original['Length']))>1e-6 or abs(float(placement['W'])-float(original['Width']))>1e-6:
                errors.append('changed dimensions')
            if rotation==90:length,width=width,length
            x=int(placement['X']);y=int(placement['Y']);number=int(placement['BoardNo'])
            rectangle=(x,y,x+length,y+width)
            if x<0 or y<0 or x+length>bw or y+width>bh:errors.append('out of bounds')
            for a,b,c,d in boards[number]:
                if x<c and a<x+length and y<d and b<y+width:errors.append('overlap')
            boards[number].append(rectangle)
            if original['Color']=='1':priority_boards.add(number)
            else:ordinary_by_board[number]+=1
    if any(seen[key]>expected[key] for key in seen):errors.append('duplicate/extra item')
    if row['complete'] and seen!=expected:errors.append('missing item')
    if sum(expected.values())-sum(seen.values())!=row['unplaced']:errors.append('unplaced count mismatch')
    report=json.loads(packing_report_path(folder / 'packing' / case).read_text(encoding='utf-8'))
    # Allocation comparisons retain bound inputs and secondary utilization metrics.
    row['allocation']=report.get('priorityTimeAllocation')
    row['equivalentContainerCount']=report.get('equivalentContainerCount')
    old_schema=report.get('schemaVersion','1.0').startswith('1.')
    average=report.get('actualAverageUtilization')
    row['U_act']=report.get('U_act',None if old_schema else average)
    row['U_eq']=report.get('U_eq',report.get('equivalentAverageUtilization',average if old_schema else None))
    if args.comparison=='allocation' and row['version']=='after':
        allocation=row.get('allocation')
        if not allocation:
            errors.append('missing allocation lower bounds')
        else:
            expected_quota=int(protocol['packing_seconds']*1000*min(1.0,
                allocation['priorityLowerBound']/max(1,allocation['totalLowerBound'])))/1000
            times=row['timing_seconds']
            if abs(times['priorityStageAllocation']-expected_quota)>0.0011:
                errors.append('incorrect allocation ratio')
            available=max(0,expected_quota-times['prioritySolve']-times.get('allocationLowerBounds',0))
            requested=report['repackMonitoring']['priority']['requestedTimeLimitSeconds']
            # Stage entry/preparation overhead can only reduce the requested optimization time.
            if requested>available+0.010:
                errors.append('lower-bound/initial time not deducted from quota')
    if len(boards)!=report['boardCount']:errors.append('board count mismatch')
    if priority_boards!=set(range(1,report['priorityBoardCount']+1)):errors.append('priority board ordering mismatch')
    inserted=sum(count for board,count in ordinary_by_board.items() if board<=report['priorityBoardCount'])
    stats=row.get('insertion')
    if stats and stats.get('executed'):
        if stats['candidatePoolBuilds']>1:errors.append('candidate pool rebuilt')
        if stats['directSuccesses']+stats['repackSuccesses']!=inserted:errors.append('insertion count mismatch')
    row['independentAudit']=dict(passed=not errors,errors=dict(collections.Counter(errors)),
        placed=sum(seen.values()),unplaced=sum(expected.values())-sum(seen.values()),insertedOrdinaryItems=inserted)
    (folder/'independent-audit.json').write_text(json.dumps(row['independentAudit'],indent=2),encoding='utf-8')
    measurements.append(row)
if not args.allow_partial and len(measurements)!=expected_runs:parser.error(f'All {expected_runs} runs must finish before final summary')
pairs={}
for row in measurements:pairs.setdefault((row['family'],row['case']),{})[row['version']]=row
summary=dict(runs=len(measurements),completeStudy=len(measurements)==expected_runs,
    auditsPassed=sum(row['independentAudit']['passed'] for row in measurements),frozenInputsVerified=True,families={},pairs=[])
summary['beforeJarSha256']=protocol['before_jar_sha256']
summary['afterJarSha256']=sorted({row['jar_sha256'] for row in measurements if row['version']=='after'})
def feasible(row):
    return row['complete'] and row['valid'] and row['independentAudit']['passed']

lines=['# 插入阶段修改前后验证','',f"状态：{'完成' if len(measurements)==expected_runs else '进行中'}；排样预算 {protocol['packing_seconds']} 秒，单板初排上限 1 秒；每 JVM 2 GiB、单活动处理器、Serial GC，最多 {protocol['workers']} 例并行。",'',
    '两版本使用相同原始 JSON 和同一份冻结 NFP 组块，分别在新 JVM 重放排样。NFP 未重新计算，时间列为零。优先阶段继续使用原数量配额；新版本启用轻量候选、直接填空、单板验证和普通初排时间保留。', '',
    '独立审查导出 CSV 的原始 ID/数量、尺寸、允许旋转、板材边界、不重叠及优先板顺序；完整性与板数共同报告。部分布局只比较未排数量，不填写完整解目标值。', '']
if (root/'tests.json').exists():
    tests=json.loads((root/'tests.json').read_text())
    lines[4:4]=[f"代码测试：{tests['tests']} 项通过，失败 {tests['failures']}，错误 {tests['errors']}。冻结输入和组块文件的 SHA-256 已核对。",'']
for family in ['industrial','ALClass']:
    subset=[row for row in measurements if row['family']==family]
    summary['families'][family]={version:dict(runs=sum(row['version']==version for row in subset),
        complete=sum(row['version']==version and row['complete'] and row['valid'] and row['independentAudit']['passed'] for row in subset)) for version in ['before','after']}
    lines += [f'## {family}', '', '| 案例 | 修改前 (Np,Nb) | 修改后 (Np,Nb) | 插入时间：前/后(s) | 未排：前/后 | 判断 |',
              '| --- | ---: | ---: | ---: | ---: | --- |']
    keys=sorted([key for key in pairs if key[0]==family],key=lambda key:int(key[1][5:]) if family=='ALClass' else key[1])
    for key in keys:
        a=pairs[key].get('before');b=pairs[key].get('after')
        if not a or not b:continue
        def objective(row):return f"({row['Np']},{row['Nb']})" if feasible(row) else '—'
        judgment='未获得配对完整解'
        if feasible(a) and feasible(b):
            old=(a['Np'],a['Nb']);new=(b['Np'],b['Nb'])
            judgment='板数相同' if old==new else '板数改善' if new<old else '板数变差'
        elif not feasible(a) and feasible(b):judgment='新增完整解'
        elif feasible(a) and not feasible(b):judgment='丢失完整解'
        if not a['independentAudit']['passed'] or not b['independentAudit']['passed']:judgment='独立审查失败'
        summary['pairs'].append(dict(family=family,case=key[1],judgment=judgment,before=a,after=b))
        lines.append(f"| {key[1]} | {objective(a)} | {objective(b)} | {a['timing_seconds']['ordinaryInsertion']:.3f} / "
            f"{b['timing_seconds']['ordinaryInsertion']:.3f} | {a['unplaced']} / {b['unplaced']} | {judgment} |")
    values=summary['families'][family]
    lines += ['',f"完整且合法：修改前 {values['before']['complete']}/{values['before']['runs']}，修改后 {values['after']['complete']}/{values['after']['runs']}。",'']
    totals={version:sum(row['timing_seconds']['ordinaryInsertion'] for row in subset if row['version']==version)
            for version in ['before','after']}
    values['insertionTotalsSeconds']=totals
    if totals['before']>0 and values['before']['runs']==values['after']['runs']:
        reduction=(1-totals['after']/totals['before'])*100
        values['insertionTimeReductionPercent']=reduction
        direction='减少' if reduction>=0 else '增加'
        lines += [f"插入累计实际用时：{totals['before']:.3f} → {totals['after']:.3f} 秒，{direction} {abs(reduction):.2f}%。"
            '该指标包含软截止和搜索策略改变，不代表等量搜索的加速比。','']
lines += ['## 解释与复现','',
    '普通初排保留时间采用普通件面积下界 × 单板初排上限 × 2，并截断到全局剩余时间；这是时间估计而非完整解保证。插入软截止只结束插入，普通件仍可在全局截止前继续排样。', '',
    '直接填空和找到完整单板即停止会改变后续布局，不能承诺坐标或最终板数逐字节不变。表中如有质量变化应一并报告。总运行时间可能仍接近 600 秒，节省的插入时间会用于后续初排与优化。', '',
    '本轮是非独占机器上的单次配对验证。时间差包含运行波动，不用于统计显著性结论。protocol.json 保存输入、NFP 哈希与运行参数；每例 before/after 保存完整输出、measurement.json 和独立审查结果。']
prior_changes=[]
for row in measurements:
    if row['family']!='ALClass' or row['version']!='before':continue
    prior=Path('data/verification/nfp-large-20261103/alclass-comparison-final')/row['case']/'LARGE_SCALE/measurement.json'
    if prior.exists():
        previous=json.loads(prior.read_text())
        if previous.get('complete')!=row['complete']:
            prior_changes.append(dict(case=row['case'],previous_complete=previous.get('complete'),
                replay_before_complete=row['complete']))
summary['referenceChangesFromPreviousStudy']=prior_changes
if prior_changes:
    lines += ['', '## 与上一轮记录的区别', '',
        '上一轮包含 NFP 前置步骤，本轮固定组块只重放排样。进程起始状态及限时搜索的运行波动可能影响结果；完整解率和时间比较一律采用本轮配对数据。']
    for item in prior_changes:
        lines.append(f"- {item['case']}：上一轮 complete={item['previous_complete']}，本轮修改前 complete={item['replay_before_complete']}。")
after_al=[row for row in measurements if row['family']=='ALClass' and row['version']=='after' and row.get('insertion')]
if after_al:
    lines += ['', '## 新版 ALClass 插入监控', '',
        '| 案例 | 候选类型 | 候选池构造次数 | 直接/重排成功 | 单板重排尝试 | 插入时间(s) | 保留初排(s) | 停止原因 |',
        '| --- | ---: | ---: | ---: | ---: | ---: | ---: | --- |']
    for row in sorted(after_al,key=lambda row:int(row['case'][5:])):
        s=row['insertion']
        lines.append(f"| {row['case']} | {s['candidateTypes']} | {s['candidatePoolBuilds']} | "
            f"{s['directSuccesses']} / {s['repackSuccesses']} | {s['repackAttempts']} | {s['elapsedSeconds']:.3f} | "
            f"{s['reservedOrdinaryInitialSeconds']:.3f} | {s['stopReason']} |")
# Reuse the same independent geometry/quantity audit, but describe the actual intervention.
if args.comparison=='allocation':
    summary['comparison']='priority_lower_bound_ratio'
    lines=['# 优先阶段下界比例分配：300秒工业案例验证','',
        f"状态：{'完成' if summary['completeStudy'] else '进行中'}；{len(measurements)}/{expected_runs} 次运行，独立审查通过 {summary['auditsPassed']} 次。",'',
        f"每例排样预算 {protocol['packing_seconds']} 秒，初排每板1秒，堆上限2GiB，单活动处理器、Serial GC，最多{protocol['workers']}例并行。两个版本均保留上一轮插入优化；本轮仅改变混排的优先阶段配额及其预计算和报告。",'',
        '修改前：总时间×优先组块数量/全部组块数量。修改后：总时间×优先矩形下界/全部矩形下界，比例截断到[0,1]。下界计算及优先初排均扣除优先配额，初排不受软配额限制。插入预留普通初排时间的策略保持一致。', '',
        '下界针对固定NFP组块的外接矩形，逐副本计数并尊重逐件旋转方向；取面积、DFF和适用时BM下界的最大值，不是原始多边形问题的全局最优下界。未新增“达到下界立即停止优先优化”的条件。', '',
        '两版本重放相同冻结NFP文件；NFP不重算。原始输入及NFP哈希已核对；独立审查CSV的ID/数量、尺寸、方向、边界、不重叠及优先板顺序。', '',
        '| 案例 | 修改前(Np,Nb) | 修改后(Np,Nb) | 优先配额 前→后(s) | LBp/LBall | 判断 |',
        '| --- | ---: | ---: | ---: | ---: | --- |']
    for pair in summary['pairs']:
        a,b=pair['before'],pair['after'];allocation=b.get('allocation') or {}
        def obj(row):return f"({row['Np']},{row['Nb']})" if feasible(row) else f"不完整({row['unplaced']}未排)"
        lines.append(f"| {pair['case']} | {obj(a)} | {obj(b)} | "
            f"{a['timing_seconds']['priorityStageAllocation']:.3f} → {b['timing_seconds']['priorityStageAllocation']:.3f} | "
            f"{allocation.get('priorityLowerBound','—')}/{allocation.get('totalLowerBound','—')} | {pair['judgment']} |")
    judgments=collections.Counter(pair['judgment'] for pair in summary['pairs'])
    summary['judgments']=dict(judgments)
    lines+=['',f"结果分类：{dict(judgments)}。",'',
        '| 案例 | 优先初排 前/后(s) | 优先优化 前/后(s) | 插入 前/后(s) | 普通初排 前/后(s) | 普通优化 前/后(s) | 下界预计算 后(s) | 实际总时间 前/后(s) |',
        '| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |']
    for pair in summary['pairs']:
        a,b=pair['before'],pair['after'];ta,tb=a['timing_seconds'],b['timing_seconds']
        columns=[f"{ta[k]:.3f}/{tb[k]:.3f}" for k in ['prioritySolve','priorityOptimize','ordinaryInsertion','ordinarySolve','ordinaryOptimize']]
        lines.append('| '+pair['case']+' | '+' | '.join(columns)+f" | {tb.get('allocationLowerBounds',0):.3f} | {ta['totalPacking']:.3f}/{tb['totalPacking']:.3f} |")
    lines+=['', '| 案例 | 等效板数 前→后 | 等效利用率 U_eq 前→后(%) |',
        '| --- | ---: | ---: |']
    secondary=collections.Counter()
    for pair in summary['pairs']:
        a,b=pair['before'],pair['after']
        if not (feasible(a) and feasible(b)):continue
        old,new=a.get('equivalentContainerCount'),b.get('equivalentContainerCount')
        if old is None or new is None or a.get('U_eq') is None or b.get('U_eq') is None:continue
        delta=new-old
        # Secondary layout quality is only classified when the primary board tuple is unchanged.
        if (a['Np'],a['Nb'])==(b['Np'],b['Nb']):
            secondary['improved' if delta < -1e-9 else 'worse' if delta > 1e-9 else 'unchanged']+=1
        lines.append(f"| {pair['case']} | {old:.6f} → {new:.6f} | "
            f"{100*a['U_eq']:.6f} → {100*b['U_eq']:.6f} |")
    summary['secondaryQualityAtEqualBoardCounts']=dict(secondary)
    if summary['completeStudy']:
        old_complete=sum(feasible(pair['before']) for pair in summary['pairs'])
        new_complete=sum(feasible(pair['after']) for pair in summary['pairs'])
        overhead=[pair['after']['timing_seconds'].get('allocationLowerBounds',0) for pair in summary['pairs']]
        summary['allocationLowerBoundSeconds']=dict(total=sum(overhead),minimum=min(overhead),maximum=max(overhead))
        lines+=['',f"完整合法解：{old_complete}/{len(summary['pairs'])} → {new_complete}/{len(summary['pairs'])}。"
            f"新增下界预计算每例 {min(overhead):.3f}～{max(overhead):.3f} 秒，总计 {sum(overhead):.3f} 秒，均已计入排样预算。"]
        if judgments.get('板数相同',0)==len(summary['pairs']):
            lines+=['', '本轮所有案例的(Np,Nb)保持不变，未观察到实际板数提升或退化。'
                '下界比例改变了时间分配依据；在这批工业案例上的主要目标收益尚未得到验证。'
                '等效板数的微小变化应结合重复运行再判断。']
    if (root/'tests.json').exists():
        t=json.loads((root/'tests.json').read_text());lines+=['',f"代码测试：{t['tests']}项，失败{t['failures']}，错误{t['errors']}。"]
    lines+=['', '## 解释与限制', '',
        '主目标按(Np,Nb)字典序比较；先检查完整合法，再比较板数。相同板数不代表坐标或等效板数完全不变。comparison.csv 另记录等效板数、实际利用率 U_act 和等效利用率 U_eq。', '',
        '本轮为非独占机器上的单次配对验证，两个版本各在新JVM运行，修改前先运行。时间限制会改变实际搜索量，板数差异可能受到运行波动影响；不能据此声称统计显著提升。', '',
        '复现：benchmark_insertion.py --families industrial --seconds 300，指定本目录protocol.json对应的冻结JAR。每例before/after保存完整布局、日志、run-report.json、measurement.json和independent-audit.json。']
(root/'summary.json').write_text(json.dumps(summary,indent=2),encoding='utf-8')
(root/'report.md').write_text('\n'.join(lines)+'\n',encoding='utf-8')
with (root/'comparison.csv').open('w',newline='',encoding='utf-8-sig') as stream:
    fields=['family','case','before_complete','after_complete','before_Np','before_Nb','after_Np','after_Nb',
            'before_insertion_seconds','after_insertion_seconds','before_unplaced','after_unplaced','judgment',
            'before_priority_quota_seconds','after_priority_quota_seconds','priority_lower_bound','total_lower_bound',
            'allocation_lower_bound_seconds','before_equivalent_containers','after_equivalent_containers',
            'before_U_act','after_U_act','before_U_eq','after_U_eq']
    writer=csv.DictWriter(stream,fieldnames=fields);writer.writeheader()
    for pair in summary['pairs']:
        a=pair['before'];b=pair['after']
        writer.writerow(dict(family=pair['family'],case=pair['case'],before_complete=feasible(a),after_complete=feasible(b),
            before_Np=a['Np'] if feasible(a) else None,before_Nb=a['Nb'] if feasible(a) else None,
            after_Np=b['Np'] if feasible(b) else None,after_Nb=b['Nb'] if feasible(b) else None,
            before_insertion_seconds=a['timing_seconds']['ordinaryInsertion'],after_insertion_seconds=b['timing_seconds']['ordinaryInsertion'],
            before_unplaced=a['unplaced'],after_unplaced=b['unplaced'],judgment=pair['judgment'],
            before_priority_quota_seconds=a['timing_seconds']['priorityStageAllocation'],
            after_priority_quota_seconds=b['timing_seconds']['priorityStageAllocation'],
            priority_lower_bound=(b.get('allocation') or {}).get('priorityLowerBound'),
            total_lower_bound=(b.get('allocation') or {}).get('totalLowerBound'),
            allocation_lower_bound_seconds=b['timing_seconds'].get('allocationLowerBounds',0),
            before_equivalent_containers=a.get('equivalentContainerCount'),after_equivalent_containers=b.get('equivalentContainerCount'),
            before_U_act=a.get('U_act'),after_U_act=b.get('U_act'),before_U_eq=a.get('U_eq'),after_U_eq=b.get('U_eq')))
print(json.dumps({key:value for key,value in summary.items() if key!='pairs'},indent=2))
