"""Summarize isolated measurements and draw a vector four-panel comparison.

Requires reportlab only for --plot. Run after benchmark_nfp.py; incomplete studies
are rejected unless --allow-partial is deliberately specified for layout checks.
"""
import argparse
import hashlib
import json
import math
from pathlib import Path

from packing_report import packing_report_path

parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument('directory', type=Path)
parser.add_argument('--reference', type=Path, default=Path('data/verification/nfp-large-20261103/forced-legacy-final-verified/equivalence.json'))
parser.add_argument('--allow-partial', action='store_true')
parser.add_argument('--plot', action='store_true')
args = parser.parse_args()
directory = args.directory
rows = [json.loads(path.read_text()) for path in directory.glob('class*/*/measurement.json')]
rows.sort(key=lambda row: (int(row['case'][5:]), row['route']))
if not args.allow_partial and (len(rows) != 24 or not (directory / 'complete.json').exists()):
    parser.error('The twelve paired cases have not all completed')
protocol = json.loads((directory / 'protocol.json').read_text())
input_counts = {}
for entry in protocol['runs']:
    source = Path('data/ALClass') / f"{entry['case']}.json"
    if source.exists():
        raw = source.read_bytes()
        if hashlib.sha256(raw).hexdigest() != entry['input_sha256']:
            raise ValueError(f"Input changed since experiment: {source}")
        input_counts[entry['case']] = len(json.loads(raw)['items'])
# Windows Java 17 may write the console in GBK. Preserve raw logs and provide a
# separate UTF-8 view; decoding must never alter the measured files or statuses.
for log in directory.glob('class*/*/console.log'):
    content = log.read_bytes()
    try:
        decoded = content.decode('utf-8')
    except UnicodeDecodeError:
        decoded = content.decode('gb18030', errors='replace')
    log.with_name('console-utf8.log').write_text(decoded, encoding='utf-8')
legacy_check = json.loads(args.reference.read_text()) if args.reference.exists() else {}
new = [row for row in rows if row['route'] == 'LARGE_SCALE']
old = [row for row in rows if row['route'] == 'LEGACY']
def feasible(row):
    # The benchmark writes objectives only after both completeness and packing
    # verification pass. A completed process alone does not establish feasibility.
    return row.get('complete') is True and row.get('Np') is not None and row.get('Nb') is not None

summary = dict(runs=len(rows), complete_study=len(rows) == 24,
    legacy_equivalence=legacy_check.get('all_identical'),
    large_validated=sum(row['nfp_validated'] is True for row in new),
    large_complete=sum(feasible(row) for row in new),
    legacy_complete=sum(feasible(row) for row in old),
    legacy_nfp_timeouts=sum('timeout' in row['status'] or row['status'] == 'nfp_time_limit_reached' for row in old),
    out_of_memory=sum(row['status'] == 'out_of_memory' for row in rows),
    nfp_seconds_budget=protocol['nfp_seconds'], packing_seconds_budget=protocol['packing_seconds'],
    observations=rows)
new_reports = [json.loads((directory / row['case'] / 'LARGE_SCALE' / 'nfp' /
                f"{row['case']}.nfp-report.json").read_text()) for row in new
               if (directory / row['case'] / 'LARGE_SCALE' / 'nfp' / f"{row['case']}.nfp-report.json").exists()]
summary['large_bridge_directions_validated'] = sum(
    report.get('rectangleBridgeDirectionsValidated') is True for report in new_reports)
summary['beam_limits_passed'] = all(report['peakFrontierNodes'] <= report['settings']['width']
    and report['peakChildrenRetained'] <= report['settings']['width'] ** 2 for report in new_reports)
irregular_counts = {}
for path in directory.glob('class*/LARGE_SCALE/nfp/*.nfp-report.json'):
    irregular_counts[path.name.removesuffix('.nfp-report.json')] = json.loads(path.read_text())['geometricIrregularCount']
summary['case_sizes'] = {case: dict(items=input_counts.get(case), irregular=count)
                       for case, count in irregular_counts.items()}
for name, field in [('new_nfp_seconds','nfp_seconds'), ('new_sampled_peak_heap_mib','sampled_peak_heap_mib'),
                    ('new_peak_cache_entries','peak_cache_entries')]:
    values = [row[field] for row in new if row[field] is not None]
    summary[name] = dict(min=min(values), max=max(values)) if values else None
(directory / 'summary.json').write_text(json.dumps(summary, indent=2), encoding='utf-8')

def objective(row):
    if row is None or row.get('Np') is None or row.get('Nb') is None:
        return '—'
    return f"({row['Np']}, {row['Nb']})"

lines = ['# 大规模 NFP 路线验证与 ALClass 对照', '',
    f"状态：{'已完成 12 组配对实验' if len(rows) == 24 else '进行中，不作为最终结果'}。", '',
    f"原十二工业案例强制旧路线：{'12/12 与修改前逐字节一致' if legacy_check.get('all_identical') else '请查看独立验证文件'}。", '',
    f"共同预算：NFP {protocol['nfp_seconds']:g} 秒、排样 {protocol['packing_seconds']:g} 秒；每 JVM 最大堆 2 GiB、单活动处理器、Serial GC。最多 {protocol['concurrent_workers']} 个不同案例并行，案例内两路线顺序运行。初排单板 1 秒限制保留。正式程序的全局排样时间仍为 600 秒。", '',
    f"新路线：{summary['large_validated']}/{len(new)} 通过原始 ID 完整覆盖、优先级、几何和方向检查，{summary['large_bridge_directions_validated']}/{len(new)} 通过矩形桥接方向检查；{summary['large_complete']}/{len(new)} 获得完整排样解。旧路线 NFP 超时 {summary['legacy_nfp_timeouts']}/{len(old)}。本批测得内存溢出 {summary['out_of_memory']} 次。", '',
    '| 案例 | 原物品/不规则数 | 新 NFP(s) | 旧 NFP(s) | 新/旧采样堆峰值(MiB) | 新/旧缓存峰条目 | 新 (Np,Nb) | 旧 (Np,Nb) |',
    '| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |']
if new_reports:
    settings = new_reports[0]['settings']
    note = (f"新路线参数：w={settings['width']}，根/后续物品预选上限 "
        f"{settings['rootItemLimit']}/{settings['childItemLimit']}，每对最多采样 "
        f"{settings['sampledPositionsPerPair']} 个位置、保留 {settings['positionsPerPair']} 个，"
        f"每块最多 {settings['maxMembers']} 件，每根 {settings['rootSeconds']:g} 秒。"
        "旧路线保留原默认参数（束宽 5）。这是两种路线的默认配置比较，并非只改变缓存的消融实验。")
    lines[6:6] = [note, '']
test_path = directory / 'tests.json'
if test_path.exists():
    tests = json.loads(test_path.read_text())
    lines[4:4] = [f"干净构建测试：{tests['tests']} 项，失败 {tests['failures']}，错误 {tests['errors']}。", '']
by_case = {row['case']: {} for row in rows}
for row in rows:
    by_case[row['case']][row['route']] = row
for case in sorted(by_case, key=lambda name: int(name[5:])):
    a = by_case[case].get('LARGE_SCALE'); b = by_case[case].get('LEGACY')
    def fmt(row, field, precision=2):
        return '—' if row is None or row.get(field) is None else f'{row[field]:.{precision}f}'
    old_time = fmt(b, 'nfp_seconds', 3)
    if b and b['status'] == 'nfp_time_limit_reached':
        old_time += '（时限截断）'
    size = f"{input_counts.get(case, '—')} / {irregular_counts.get(case, '—')}"
    lines.append(f"| {case} | {size} | {fmt(a, 'nfp_seconds', 3)} | {old_time} | "
        f"{fmt(a, 'sampled_peak_heap_mib')} / {fmt(b, 'sampled_peak_heap_mib')} | "
        f"{fmt(a, 'peak_cache_entries', 0)} / {fmt(b, 'peak_cache_entries', 0)} | {objective(a)} | {objective(b)} |")
lines += ['', 'Np 为含优先件的板数，Nb 为总板数。优化达到时限且已有完整合法解时可报告目标值；NFP 或初排尚未完成时留空。', '',
    '新路线在搜索时限内可将未拼接物品保留为单件；旧路线没有完整输出时不能继续排样。这组实验衡量给定资源下的可解性，不能因旧路线超时就判断新路线最终解质量更优，也不能把 60 秒截断值视为旧路线自然完成时间并计算精确加速比。', '',
    '堆峰值以 20 毫秒间隔采样 JVM 已用堆，可能漏过短暂峰值；不是进程驻留内存或精确存活对象大小。新缓存最多 4096 条且保守容量估算不超过 64 MiB；旧缓存字节数未估算，原始报告为 null。两条路线的缓存键和内容不同，条目数也不等价于等量字节。', '',
    '该批为单次受限资源验证，运行机器并非独占，计时亦受并行验证任务影响。论文定量比较应在独占机器上串行重复，保留超时截断标记，不从本批数据推断统计显著性。', '',
    '原始记录：protocol.json、各案例各路线的 measurement.json / console.log / nfp/*.nfp-report.json，以及完整排样目录。comparison.csv 为原始汇总表，summary.json 为此说明的数值来源。']
incomplete = [row for row in new if not feasible(row)]
if incomplete:
    lines += ['', '## 后续排样未完成的案例', '',
              '| 案例 | 停止阶段 | 优先初排(s) | 优先优化(s) | 普通件插入(s) | 未排块数 |',
              '| --- | --- | ---: | ---: | ---: | ---: |']
    for row in incomplete:
        case = row['case']
        path = packing_report_path(directory / case / 'LARGE_SCALE' / 'packing' / case)
        if not path.exists():
            continue
        report = json.loads(path.read_text(encoding='utf-8'))
        timing = report['timingSeconds']
        lines.append(f"| {case} | {report.get('timeoutStage')} | {timing['prioritySolve']:.3f} | "
            f"{timing['priorityOptimize']:.3f} | {timing['ordinaryInsertion']:.3f} | {row['unplaced']} |")
    lines += ['', '此处未排数量按 NFP 后的输入块统计，不是原始多边形数量。插入阶段的停止条件沿用现有全局时限；本次修改没有调整后续排样算法或截取部分板数作为完整目标值。']
(directory / 'report.md').write_text('\n'.join(lines) + '\n', encoding='utf-8')

if args.plot:
    from reportlab.graphics import renderPDF, renderSVG
    from reportlab.graphics.charts.lineplots import LinePlot
    from reportlab.graphics.shapes import Drawing, Line, String
    from reportlab.graphics.widgets.markers import makeMarker
    from reportlab.lib import colors
    drawing = Drawing(540, 430)
    blue = colors.HexColor('#0072B2'); orange = colors.HexColor('#D55E00')
    green = colors.HexColor('#009E73'); purple = colors.HexColor('#7A5195')
    def legend(x, y, label, color, dashed=False):
        drawing.add(Line(x, y, x+17, y, strokeColor=color, strokeWidth=1.1,
                         strokeDashArray=[3,2] if dashed else None))
        drawing.add(String(x+22, y-2, label, fontName='Helvetica', fontSize=7.5))
    legend(43, 419, 'New route', blue)
    legend(170, 419, 'Legacy (time-censored)', orange, True)
    if args.allow_partial:
        drawing.add(String(350, 417, 'LAYOUT CHECK / PARTIAL DATA', fontSize=8, fillColor=orange))
    def panel(x, y, title, series, palette, markers, joined=True):
        plot = LinePlot()
        plot.x = x; plot.y = y; plot.width = 205; plot.height = 110
        plot.data = series; plot.joinedLines = int(joined)
        plot.xValueAxis.valueMin = .5; plot.xValueAxis.valueMax = 12.5
        plot.xValueAxis.valueSteps = list(range(1,13))
        plot.xValueAxis.labels.fontSize = 7
        plot.yValueAxis.labels.fontSize = 7
        maximum = max(value for group in series for _, value in group)
        rough = max(maximum / 4, .1)
        magnitude = 10 ** math.floor(math.log10(rough))
        step = next(factor*magnitude for factor in [1,2,5,10] if factor*magnitude >= rough)
        plot.yValueAxis.valueMin = 0; plot.yValueAxis.valueMax = math.ceil(maximum*1.04/step)*step
        plot.yValueAxis.valueStep = step
        plot.yValueAxis.visibleGrid = True
        plot.yValueAxis.gridStrokeColor = colors.HexColor('#dddddd')
        plot.yValueAxis.gridStrokeWidth = .3
        for axis in [plot.xValueAxis, plot.yValueAxis]:
            axis.strokeColor = colors.HexColor('#444444'); axis.strokeWidth = .5
            axis.labels.fontName = 'Helvetica'
        for i, color in enumerate(palette):
            plot.lines[i].strokeColor = color; plot.lines[i].strokeWidth = 1
            plot.lines[i].symbol = makeMarker(markers[i], size=4, fillColor=color, strokeColor=color)
            if i == 1: plot.lines[i].strokeDashArray = [3,2]
        drawing.add(plot)
        drawing.add(String(x-10, y+128, title, fontName='Helvetica-Bold', fontSize=9))
        drawing.add(String(x+64, y-25, 'ALClass case index', fontName='Helvetica', fontSize=7.5))
    for (x,y,title,field,scale) in [(44,272,'(a) NFP elapsed time (s)','nfp_seconds',1),
        (310,272,'(b) Sampled peak used heap (MiB)','sampled_peak_heap_mib',1),
        (44,72,'(c) Peak cache entries (thousands)','peak_cache_entries',.001)]:
        series = [[(int(row['case'][5:]), row[field]*scale) for row in group if row.get(field) is not None]
                  for group in [new,old]]
        panel(x,y,title,series,[blue,orange],['FilledCircle','Cross'])
    quality = [[(int(row['case'][5:]), row[field]) for row in new if row.get(field) is not None] for field in ['Np','Nb']]
    if any(quality):
        panel(310,72,'(d) Final boards (new route only)',quality,[green,purple],['FilledCircle','Square'],joined=False)
        legend(330,217,'Priority boards (Np)',green)
        legend(440,217,'Total boards (Nb)',purple,True)
    drawing.add(String(35,24,'Only complete verified layouts have objectives; missing points indicate incomplete runs.', fontName='Helvetica', fontSize=7.5))
    drawing.add(String(35,12,'Legacy times are censored at the NFP limit. Heap peaks use 20 ms samples.', fontName='Helvetica', fontSize=7.5))
    renderPDF.drawToFile(drawing, str(directory / 'comparison.pdf'))
    renderSVG.drawToFile(drawing, str(directory / 'comparison.svg'))
    (directory / 'figure-caption.txt').write_text(
        f"Resource-limited comparison on the twelve ALClass cases. Each route runs in a fresh JVM "
        f"with a 2 GiB maximum heap, one active processor and Serial GC, with NFP and packing limits "
        f"of {protocol['nfp_seconds']:g} and {protocol['packing_seconds']:g} seconds. "
        f"At most {protocol['concurrent_workers']} ALClass benchmark cases run concurrently. "
        "Separate legacy-equivalence validation also ran during the initial batch; this was not an exclusive-machine timing study. "
        "Panels show (a) observed NFP elapsed time, (b) sampled peak used heap, "
        "(c) peak cache entry count and (d) final priority-board count Np and total-board count Nb "
        "for complete, verified new-route layouts. Crosses mark the time-censored legacy observations; "
        "these are not natural completion times or completion-memory peaks. Cache entries differ in "
        "contents between routes and do not represent equal byte sizes. Heap sampling interval is "
        "20 ms. Points are single measurements, without repeats or confidence intervals. "
        "Missing objectives represent incomplete runs and must not be treated as zero board counts.\n",
        encoding='utf-8')
print(json.dumps({key:value for key,value in summary.items() if key != 'observations'}, indent=2))
