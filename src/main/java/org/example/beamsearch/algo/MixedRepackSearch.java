package org.example.beamsearch.algo;

import org.example.beamsearch.application.MixedRepackConfig;
import org.example.beamsearch.application.PackingConvergenceRecorder;
import org.example.beamsearch.application.PackingDeadline;
import org.example.beamsearch.common.*;
import org.example.beamsearch.spacemanager.SpaceManager;

import java.util.*;
import java.util.function.LongSupplier;

/**
 * 混排专用的限时变邻域调度。复用原局部 Beam 求解器，不改变初排、插入或纯矩形优化。
 * 工作解可接受合法的部分搬运；返回值始终是按板数、等效矩形板数排序的历史最好完整解。
 */
final class MixedRepackSearch {
    private final BeamSearch search;
    private final Instance instance;
    private final Random random;
    private final PackingConvergenceRecorder.Stage progress;
    private final RepackStatistics stats;
    private final LongSupplier clock;
    private ArrayList<Solution> working;
    private ArrayList<Solution> best;
    private double bestEquivalent;
    private double significantEquivalent;
    private long start, deadline, lastBest, stagnationMs, firstProbeMs, earlyStopMs, donorSliceMs;
    private double smallCostNanos, largeCostNanos;
    private double largeShare = MixedRepackConfig.INITIAL_LARGE_TIME_SHARE;
    private boolean expanded;
    private long shareWindowStart;
    private double largeCostAtWindowStart;
    private boolean largeImprovedInWindow;
    private final boolean priorityBatchStopping;
    private PriorityBatchStop priorityStop;

    MixedRepackSearch(BeamSearch search, Instance instance, Random random,
                      PackingConvergenceRecorder.Stage progress, RepackStatistics stats) {
        this(search, instance, random, progress, stats, PackingDeadline::nowMillis);
    }

    /** 可注入时钟，使截止、轮换和扩张测试无需真实休眠。 */
    MixedRepackSearch(BeamSearch search, Instance instance, Random random,
                      PackingConvergenceRecorder.Stage progress, RepackStatistics stats, LongSupplier clock) {
        this(search, instance, random, progress, stats, clock, false);
    }

    /** 优先专用停止必须由协调器显式启用，不根据颜色或是否开启统计推断。 */
    MixedRepackSearch(BeamSearch search, Instance instance, Random random,
                      PackingConvergenceRecorder.Stage progress, RepackStatistics stats, LongSupplier clock,
                      boolean priorityBatchStopping) {
        this.search = search;
        this.instance = instance;
        this.random = random;
        this.progress = progress;
        this.stats = stats;
        this.clock = clock;
        this.priorityBatchStopping = priorityBatchStopping;
    }

    ExecutionResult solve(ExecutionResult result, long requestedDeadline) {
        start = now();
        deadline = requestedDeadline;
        if (PackingDeadline.current() != null) deadline = Math.min(deadline, PackingDeadline.current().deadlineMillis());
        long budget = Math.max(0L, deadline - start);
        stats.mixedAdaptive = true;
        stats.executed = true;
        stats.requestedTimeLimitMs = budget;
        stats.boardCountBefore = result.solutions.size();
        stats.maxReceiverCount = Math.min(2, Math.max(0, result.solutions.size() - 1));
        stagnationMs = Math.min(budget, Math.max(MixedRepackConfig.milliseconds(MixedRepackConfig.MIN_STAGNATION_SECONDS),
                Math.min(MixedRepackConfig.milliseconds(MixedRepackConfig.MAX_STAGNATION_SECONDS),
                        (long) (budget * MixedRepackConfig.STAGNATION_BUDGET_FRACTION))));
        firstProbeMs = (long) (budget * MixedRepackConfig.FIRST_LARGE_PROBE_FRACTION);
        earlyStopMs = Math.min(budget, Math.max(4 * stagnationMs,
                (long) (budget * MixedRepackConfig.EARLY_STOP_BUDGET_FRACTION)));
        donorSliceMs = Math.max(1L, Math.min(MixedRepackConfig.milliseconds(MixedRepackConfig.DONOR_SLICE_SECONDS),
                (long) (budget * MixedRepackConfig.DONOR_BUDGET_FRACTION)));
        working = new ArrayList<>(result.solutions);
        best = new ArrayList<>(working);
        bestEquivalent = significantEquivalent = equivalent(working);
        if (priorityBatchStopping) priorityStop = new PriorityBatchStop(start, budget, best.size(), bestEquivalent, stats);
        lastBest = start;
        shareWindowStart = start;
        System.out.printf(Locale.ROOT,
                "Mixed adaptive repack: budget=%.3fs, stagnation=%.3fs, donor slice=%.3fs, receiver pool=%d.%n",
                budget / 1000.0, stagnationMs / 1000.0, donorSliceMs / 1000.0, MixedRepackConfig.RECEIVER_POOL_SIZE);

        while (!stop()) {
            if (working.size() < 2) { stats.stopReason = "single_board_remaining"; break; }
            // 一次有界扫描按当前低利用率优先访问，每张板都有机会；减板后重新生成索引。
            ArrayList<Integer> donors = new ArrayList<>();
            for (int i = 0; i < working.size(); i++) donors.add(i);
            Collections.shuffle(donors, random);
            donors.sort(Comparator.comparingDouble(i -> working.get(i).getUtilization()));
            int bestCountAtSweepStart = best.size();
            double bestAtSweepStart = bestEquivalent;
            boolean reduced = false;
            for (int donor : donors) {
                if (stop()) break;
                stats.outerLoopIterations++;
                stats.candidateBoardAttempts++;
                if (priorityStop != null) priorityStop.visited(donor);
                int countBefore = working.size();
                visit(donor, result);
                if (working.size() < countBefore) { reduced = true; break; }
            }
            if (stop()) break;
            if (reduced) continue;
            if (best.size() == bestCountAtSweepStart
                    && bestAtSweepStart - bestEquivalent < MixedRepackConfig.SIGNIFICANT_EQUIVALENT_IMPROVEMENT) {
                stats.noImprovementSweeps++;
            }
        }
        // 所有已保存 Solution 均采用替换提交，不原地修改布局，因此浅拷贝板列表就是稳定存档。
        if (!working.equals(best)) stats.incumbentRestorations++;
        result.solutions = new ArrayList<>(best);
        result.unplacedBoxes = new ArrayList<>();
        result.unplacedCounts = new int[instance.boxes.length];
        result.unplacedBoxesVol = 0;
        result.solution = best.isEmpty() ? null : best.get(best.size() - 1);
        result.setAvgUtilization();
        stats.boardCountAfter = best.size();
        stats.elapsedTimeMs = Math.max(0L, now() - start);
        stats.finalLargeTimeShare = largeShare;
        if ("not_started".equals(stats.stopReason)) stats.stopReason = "completed";
        return result;
    }

    private void visit(int donor, ExecutionResult result) {
        long sliceDeadline = Math.min(deadline, now() + donorSliceMs);
        ArrayList<Solution> receivers = new ArrayList<>(working);
        Solution donorBoard = receivers.remove(donor);
        ArrayList<Box> remaining = pieces(donorBoard);
        ArrayList<Integer> pool = receiverPool(receivers, remaining, sliceDeadline);
        stats.largestReceiverPool = Math.max(stats.largestReceiverPool, pool.size());
        ArrayList<int[]> small = new ArrayList<>(), large = new ArrayList<>();
        for (int i = 0; i < pool.size(); i++) {
            small.add(new int[]{pool.get(i)});
            for (int j = i + 1; j < pool.size(); j++) {
                small.add(new int[]{pool.get(i), pool.get(j)});
                for (int k = j + 1; k < pool.size(); k++) large.add(new int[]{pool.get(i), pool.get(j), pool.get(k)});
            }
        }
        Collections.shuffle(small, random);
        Collections.shuffle(large, random);
        if (large.size() > MixedRepackConfig.MAX_TRIPLE_CANDIDATES)
            large.subList(MixedRepackConfig.MAX_TRIPLE_CANDIDATES, large.size()).clear();
        stats.pairCandidatesGenerated += small.size();
        int si = 0, li = 0;
        boolean countedLarge = false;
        while (!stop() && now() < sliceDeadline) {
            boolean enableLarge = working.size() >= 4 && (expanded || now() - lastBest >= stagnationMs
                    || (stats.firstLargeNeighborhoodTimeMs < 0 && now() - start >= firstProbeMs)
                    || stats.noImprovementSweeps >= 2 || (priorityStop != null && priorityStop.stalled()));
            if (enableLarge && !expanded) {
                expanded = true;
                stats.neighborhoodExpansions++;
                System.out.printf(Locale.ROOT, "[Mixed neighborhood expanded] elapsed=%.3fs, stagnant=%.3fs.%n",
                        (now() - start) / 1000.0, (now() - lastBest) / 1000.0);
            }
            if (enableLarge && !countedLarge) {
                stats.tripleCandidatesGenerated += large.size();
                countedLarge = true;
            }
            // 小邻域队列耗尽不能成为透支大邻域时间份额的理由，应轮换移出板继续探索。
            boolean useLarge = enableLarge && li < large.size() && (stats.firstLargeNeighborhoodTimeMs < 0
                    || largeCostNanos < largeShare * (smallCostNanos + largeCostNanos));
            if (!useLarge && si >= small.size()) break;
            int[] chosen = useLarge ? large.get(li++) : small.get(si++);
            if (useLarge) {
                stats.maxReceiverCount = 3;
                stats.tripleRepackAttempts++;
                if (stats.firstLargeNeighborhoodTimeMs < 0) stats.firstLargeNeighborhoodTimeMs = now() - start;
            } else stats.pairRepackAttempts++;
            long attemptStart = System.nanoTime();
            long attemptDeadline = Math.min(sliceDeadline, now() + MixedRepackConfig.milliseconds(useLarge
                    ? MixedRepackConfig.TRIPLE_ATTEMPT_SECONDS : MixedRepackConfig.PAIR_ATTEMPT_SECONDS));
            // 三重截止：阶段、移出板时间片、单次局部求解；任意到时都保留原合法布局。
            ArrayList<Box> items = copy(remaining);
            for (int index : chosen) items.addAll(pieces(receivers.get(index)));
            if (now() >= attemptDeadline) break;
            Instance local = new Instance(instance, items);
            ExecutionResult candidate = search.solveRepackCandidate(local, chosen.length, false, attemptDeadline);
            long elapsed = Math.max(0L, (System.nanoTime() - attemptStart) / 1_000_000L);
            if (useLarge) stats.tripleRepackTimeMs += elapsed;
            else {
                stats.pairRepackTimeMs += elapsed;
                stats.longestPairRepackTimeMs = Math.max(stats.longestPairRepackTimeMs, elapsed);
            }
            double oldRemainingArea = area(remaining);
            boolean reduced = false;
            if (BeamSearch.validLocalResult(local, candidate, chosen.length)
                    && candidate.unplacedBoxesVol < oldRemainingArea) {
                boolean complete = candidate.unplacedBoxes.isEmpty();
                Solution rebuiltDonor = null;
                if (!complete && now() < attemptDeadline) {
                    long rebuildStart = System.nanoTime();
                    stats.sameBoardRebuildAttempts++;
                    Instance donorInstance = new Instance(instance, copy(candidate.unplacedBoxes));
                    ExecutionResult rebuilt = search.rebuildDonor(donorInstance, attemptDeadline);
                    if (BeamSearch.validLocalResult(donorInstance, rebuilt, 1) && rebuilt.unplacedBoxes.isEmpty())
                        rebuiltDonor = rebuilt.solutions.get(0);
                    stats.sameBoardRebuildTimeMs += Math.max(0L, (System.nanoTime() - rebuildStart) / 1_000_000L);
                }
                if (!complete && rebuiltDonor == null) stats.rejectedPartialTransfers++;
                else {
                    // 事务提交：接收板、残余移出板均合法才整体替换。面积不足清空原板仍允许部分搬运。
                    for (int i = 0; i < chosen.length; i++) receivers.set(chosen[i], candidate.solutions.get(i));
                    remaining = candidate.unplacedBoxes;
                    working = new ArrayList<>(receivers);
                    if (!complete) working.add(donor, rebuiltDonor);
                    working.removeIf(board -> board.getPlacedCuboid().isEmpty());
                    reduced = working.size() < receivers.size() + 1;
                    if (!useLarge) {
                        stats.successfulPairRepackAttempts++;
                        stats.successfulPairRepackTimeMs += elapsed;
                    }
                    if (reduced) {
                        stats.boardReductions++;
                        if (useLarge) stats.tripleBoardReductions++;
                        if (stats.firstBoardReductionTimeMs < 0) stats.firstBoardReductionTimeMs = now() - start;
                        if (expanded) { expanded = false; stats.neighborhoodResets++; }
                    } else stats.committedPartialTransfers++;
                    boolean improvement = saveBest();
                    if (useLarge && improvement) {
                        largeImprovedInWindow = true;
                        largeShare = Math.min(MixedRepackConfig.MAX_LARGE_TIME_SHARE, largeShare + 0.05);
                    }
                    else if (!useLarge && improvement) largeShare = Math.max(MixedRepackConfig.MIN_LARGE_TIME_SHARE, largeShare - 0.01);
                    result.solutions = new ArrayList<>(working);
                    result.setAvgUtilization();
                    if (progress != null) progress.committed(result, stats, reduced);
                    // 减板使索引失效；部分搬运不重启候选扫描、不重置时间片，避免小进展长期霸占预算。
                }
            }
            double cost = Math.max(1.0, System.nanoTime() - attemptStart);
            if (useLarge) largeCostNanos += cost;
            else smallCostNanos += cost;
            // 按停滞时间窗降低无收益的大邻域份额，始终保留最小探索份额。
            if (now() - shareWindowStart >= stagnationMs) {
                if (largeCostNanos > largeCostAtWindowStart && !largeImprovedInWindow)
                    largeShare = Math.max(MixedRepackConfig.MIN_LARGE_TIME_SHARE, largeShare - 0.025);
                shareWindowStart = now();
                largeCostAtWindowStart = largeCostNanos;
                largeImprovedInWindow = false;
            }
            if (progress != null) progress.sampleIfDue(stats);
            if (reduced) return;
        }
        if (now() >= sliceDeadline && sliceDeadline < deadline) stats.donorSliceExpirations++;
    }

    /** 低利用率、尺寸匹配、随机探索各占约1/3；池外候选可在下次访问被重新抽到。 */
    private ArrayList<Integer> receiverPool(List<Solution> boards, List<Box> remaining, long sliceDeadline) {
        int limit = Math.min(MixedRepackConfig.RECEIVER_POOL_SIZE, boards.size());
        ArrayList<Integer> ordered = new ArrayList<>();
        for (int i = 0; i < boards.size(); i++) ordered.add(i);
        ordered.sort(Comparator.comparingDouble(i -> boards.get(i).getUtilization()));
        LinkedHashSet<Integer> selected = new LinkedHashSet<>(ordered.subList(0, Math.min((limit + 2) / 3, ordered.size())));
        // 几何只对面积较合适的有限短名单评估，避免为所有板反复计算残余空间。
        ArrayList<Integer> shortlist = new ArrayList<>(ordered);
        double donorArea = area(remaining);
        shortlist.sort(Comparator.comparingDouble(i -> Math.abs((double) instance.length * instance.width
                - boards.get(i).getBoxesVolume() - donorArea)));
        Map<Integer, Double> compatibility = new HashMap<>();
        for (int i : shortlist.subList(0, Math.min(2 * limit, shortlist.size()))) {
            if (now() >= sliceDeadline) break;
            double score = 0;
            var spaces = SpaceManager.calculateResidualSpaces(instance.length, instance.width, boards.get(i).getPlacedCuboid());
            for (int p = 0; p < Math.min(8, remaining.size()); p++) {
                Box box = remaining.get(p);
                boolean fits = false;
                for (Space space : spaces) for (int[] orientation : box.variation) {
                    if (orientation[1] <= space.x2 - space.x1 && orientation[0] <= space.y2 - space.y1) fits = true;
                }
                if (fits) score += box.volume;
            }
            compatibility.put(i, score);
        }
        shortlist.sort(Comparator.<Integer>comparingDouble(i -> -compatibility.getOrDefault(i, -1.0)));
        for (int i : shortlist) { if (selected.size() >= (2 * limit + 2) / 3) break; selected.add(i); }
        Collections.shuffle(ordered, random);
        for (int i : ordered) { if (selected.size() >= limit) break; selected.add(i); }
        return new ArrayList<>(selected);
    }

    private boolean saveBest() {
        double value = equivalent(working);
        boolean fewer = working.size() < best.size();
        if (!fewer && (working.size() > best.size() || value >= bestEquivalent - 1e-9)) return false;
        best = new ArrayList<>(working);
        bestEquivalent = value;
        stats.bestCompleteImprovements++;
        if (fewer || significantEquivalent - value >= MixedRepackConfig.SIGNIFICANT_EQUIVALENT_IMPROVEMENT) {
            significantEquivalent = value;
            lastBest = now();
            stats.lastBestImprovementTimeMs = lastBest - start;
            stats.noImprovementSweeps = 0;
        }
        return true;
    }

    private boolean stop() {
        if (now() >= deadline) {
            stats.timeLimitReached = true;
            stats.stopReason = "time_limit_reached";
            return true;
        }
        if (priorityStop != null) {
            priorityStop.observe(now(), best.size(), bestEquivalent);
            // 无收益批次足够且有最低探索覆盖即可退出，不再附加完整扫描轮数条件。
            // 如果尚未试探大邻域，visit会先补一次有界试探，再在下次检查时决定退出。
            if (priorityStop.canStop(working.size(), stats.pairRepackAttempts > 0, stats.tripleRepackAttempts > 0)) {
                stats.stopReason = "priority_no_gain_batches";
                return true;
            }
        }
        // 只有有界扫描及大小邻域都已获得机会，才允许提前结束；不把小幅搬运当全局改善。
        boolean explored = working.size() < 4 || stats.tripleRepackAttempts > 0;
        if (explored && (stats.noImprovementSweeps >= MixedRepackConfig.MAX_STAGNANT_SWEEPS
                || (stats.noImprovementSweeps >= 2 && now() - lastBest >= earlyStopMs))) {
            stats.stopReason = "mixed_stagnation";
            return true;
        }
        return false;
    }

    private double equivalent(List<Solution> boards) {
        double min = Double.POSITIVE_INFINITY;
        for (Solution board : boards) min = Math.min(min, board.getBoxesVolume() / ((double) instance.length * instance.width));
        return boards.isEmpty() ? 0 : boards.size() - 1.0 + min;
    }

    private long now() { return clock.getAsLong(); }

    private static ArrayList<Box> pieces(Solution board) {
        ArrayList<Box> pieces = new ArrayList<>();
        for (PlacedCuboid piece : board.getPlacedCuboid()) pieces.add(piece.copyBoxForPiece());
        pieces.sort(Comparator.comparingDouble((Box box) -> box.volume).reversed());
        return pieces;
    }

    private static ArrayList<Box> copy(List<Box> boxes) {
        ArrayList<Box> copies = new ArrayList<>();
        for (Box box : boxes) copies.add(box.copy());
        return copies;
    }

    private static double area(List<Box> boxes) {
        double value = 0;
        for (Box box : boxes) value += box.volume;
        return value;
    }
}
