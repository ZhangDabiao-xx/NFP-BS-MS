package org.example.beamsearch.application;

import org.example.beamsearch.algo.BeamSearch;
import org.example.beamsearch.common.*;
import org.example.beamsearch.lb.solver.RectangleLowerBoundSolver;
import org.example.beamsearch.spacemanager.SpaceManager;

import java.util.*;

/**
 * 优先件构造/优化、普通件插入、普通件构造/优化共用一个案例截止时间。
 * 混排优先阶段配额按拼接后矩形下界之比计算；插入为普通初排保留时间，全局截止不变。
 */
public final class PriorityFirstPacker {
    private static final String PRIORITY_COLOR = "1";
    public static final long DEFAULT_TOTAL_SOLVE_TIME_MS = PackingRuntimeConfig.DEFAULT_TOTAL_SOLVE_TIME_MS;

    private PriorityFirstPacker() { }

    /** 兼容毫秒参数入口；该参数现在约束完整排样，而不只是重排。 */
    public static ExecutionResult solve(List<Instance> instances, int totalTimeMs) {
        return solveWithTotalTime(instances, totalTimeMs);
    }

    /** 直接调用协调器时建立预算；LoadingTestRun 已建立预算时复用同一截止时间。 */
    public static ExecutionResult solveWithTotalTime(List<Instance> instances, long totalTimeMs) {
        try (PackingDeadline ignored = PackingDeadline.openIfAbsent(totalTimeMs)) {
            return solveStages(instances, null, true);
        }
    }

    public static ExecutionResult solveRectangleWithTotalTime(List<Instance> instances, long totalTimeMs) {
        try (PackingDeadline ignored = PackingDeadline.openIfAbsent(totalTimeMs)) {
            return solveStages(instances, null, false);
        }
    }

    /** 下界计算由运行器放在共享计时作用域内；不再向排样预算外追加耗时。 */
    public static ExecutionResult solveRectangleWithTotalTime(List<Instance> instances, long totalTimeMs,
                                                               RectangleLowerBoundSolver.Result bound) {
        if (bound == null || instances == null || instances.isEmpty()
                || collectBoxes(instances).stream().anyMatch(box -> !isPriorityBox(box))) {
            throw new IllegalArgumentException("Rectangle-only packing requires a case lower bound and priority items.");
        }
        try (PackingDeadline ignored = PackingDeadline.openIfAbsent(totalTimeMs)) {
            ExecutionResult result = solveStages(instances, bound.lowerBound(), false);
            result.rectangleLowerBound = bound;
            return result;
        }
    }

    /** 每个阶段结束即检查全局到时；超时只整理现有合法布局，不再继续搜索或补排。 */
    private static ExecutionResult solveStages(List<Instance> groupedInstances, Integer rectangleLowerBound,
                                               boolean mixedOptimization) {
        PackingDeadline budget = PackingDeadline.current();
        if (groupedInstances == null || groupedInstances.isEmpty()) {
            return emptyResult();
        }
        List<Box> allBoxes = collectBoxes(groupedInstances);
        Instance first = findFirstInstance(groupedInstances);
        if (allBoxes.isEmpty() || first == null) {
            return emptyResult();
        }
        validateSameBoardSize(groupedInstances, first);
        Container container = mixedOptimization
                ? new Container("mixed", first.getBoardLengthMm(), first.getBoardWidthMm(), 0)
                : new Container("mixed", first.length / 10.0, first.width / 10.0, 0);
        // 后续残余 Instance 会改写 Box.count/typeNum；保存原计数以正确报告超时未排件。
        Map<Box, Integer> originalCounts = new IdentityHashMap<>();
        for (Box box : allBoxes) {
            originalCounts.put(box, box.count);
        }
        List<Box> priorityBoxes = new ArrayList<>();
        for (Box box : allBoxes) {
            if (isPriorityBox(box)) {
                priorityBoxes.add(box);
            }
        }
        boolean hasOrdinary = countWorkpieces(allBoxes) > countWorkpieces(priorityBoxes);
        long quotaStart = PackingDeadline.nowMillis();
        StageLowerBound priorityAllocationBound = null;
        StageLowerBound totalAllocationBound = null;
        long allocationTime = 0;
        // 只在优先/普通并存时计算配额下界；纯矩形入口保留原来的全预算及停止条件。
        long priorityQuota = priorityBoxes.isEmpty() ? 0 : budget.limitMs();
        if (hasOrdinary && !priorityBoxes.isEmpty()
                && !budget.expired("time_allocation_lower_bounds")) {
            priorityAllocationBound = StageLowerBoundCalculator.calculate(
                    new Instance(new ArrayList<>(priorityBoxes), container), "allocation_priority_rectangles",
                    () -> budget.expired("time_allocation_lower_bounds"));
            // 第一项计算到全局截止时不再启动第二项计算或任何排样阶段。
            if (!budget.expired("time_allocation_lower_bounds")) {
                totalAllocationBound = StageLowerBoundCalculator.calculate(
                        new Instance(new ArrayList<>(allBoxes), container), "allocation_all_rectangles",
                        () -> budget.expired("time_allocation_lower_bounds"));
                priorityQuota = priorityStageBudgetMs(budget.limitMs(), priorityAllocationBound.lowerBound(),
                        totalAllocationBound.lowerBound());
            } else {
                priorityQuota = 0;
            }
            allocationTime = PackingDeadline.nowMillis() - quotaStart;
            if (totalAllocationBound != null) {
                System.out.printf(Locale.ROOT,
                        "Priority allocation: LBp=%d, LBall=%d, quota=%.3fs, lower-bound calculation=%.3fs.%n",
                        priorityAllocationBound.lowerBound(), totalAllocationBound.lowerBound(),
                        priorityQuota / 1000.0, allocationTime / 1000.0);
            }
        }
        long[] times = new long[5];
        ExecutionResult priorityBoards = null;
        ExecutionResult ordinaryBoards = null;
        RepackStatistics priorityStats = RepackStatistics.notRun("no_priority_workpieces");
        RepackStatistics ordinaryStats = RepackStatistics.notRun("no_remaining_ordinary_workpieces");
        InsertionStatistics insertionStats = new InsertionStatistics();

        if (!priorityBoxes.isEmpty() && !budget.expired("priority_initial")) {
            Instance priorityInstance = new Instance(new ArrayList<>(priorityBoxes), container);
            System.out.println("Stage: priority_initial");
            long priorityStart = PackingDeadline.nowMillis();
            priorityBoards = solveNewBoards(priorityInstance, budget.deadlineMillis());
            times[0] = PackingDeadline.nowMillis() - priorityStart;
            priorityStats = RepackStatistics.notRun("global_time_limit_reached");
            if (!budget.expired("priority_initial")) {
                requireAllWorkpiecesPlaced(priorityBoards, priorityInstance, "priority packing");
                // 初排仍只受全局时限；下界预计算和初排均从优先配额扣除，不能额外增加预算。
                long priorityDeadline = Math.min(budget.deadlineMillis(),
                        (priorityAllocationBound == null ? priorityStart : quotaStart) + priorityQuota);
                long start = PackingDeadline.nowMillis();
                System.out.println("Stage: priority_optimization");
                // 按入口显式选择策略：混排即使只有优先件也走新调度，CLASSData仍走原优化器。
                priorityBoards = mixedOptimization
                        ? (hasOrdinary && MixedRepackConfig.ENABLE_PRIORITY_BATCH_STOP
                                ? GlobalRepackOptimizer.optimizeMixedPriorityUntil(priorityInstance, priorityBoards,
                                        priorityDeadline, PackingConvergenceRecorder.PRIORITY)
                                : GlobalRepackOptimizer.optimizeMixedUntil(priorityInstance, priorityBoards,
                                        priorityDeadline, PackingConvergenceRecorder.PRIORITY))
                        : GlobalRepackOptimizer.optimizeUntil(priorityInstance, priorityBoards,
                                priorityDeadline, rectangleLowerBound == null ? 0 : rectangleLowerBound,
                                PackingConvergenceRecorder.PRIORITY);
                times[1] = PackingDeadline.nowMillis() - start;
                priorityStats = priorityBoards.repackStatistics;
                budget.expired("priority_optimization");
            }
        }

        Instance mixedInstance = null;
        boolean[] ordinaryTypes = null;
        if (hasOrdinary && !priorityBoxes.isEmpty() && !budget.expired("ordinary_insertion")) {
            mixedInstance = new Instance(new ArrayList<>(allBoxes), container);
            ordinaryTypes = buildOrdinaryTypeMask(mixedInstance);
            // 没有普通件时跳过插入，纯矩形案例仍使用同一全局截止时间。
            if (priorityBoards != null) {
                long start = PackingDeadline.nowMillis();
                System.out.println("Stage: ordinary_insertion");
                long areaBound = ordinaryAreaLowerBound(allBoxes, container);
                long remaining = Math.max(0L, budget.deadlineMillis() - start);
                long reserve = ordinaryInitialReserveMs(remaining, areaBound);
                long insertionDeadline = Math.max(start, budget.deadlineMillis() - reserve);
                BeamSearch insertion = new BeamSearch(createSpaceManager(mixedInstance), mixedInstance);
                priorityBoards = insertion.packIntoExistingBoardsUntil(priorityBoards.boardStates,
                        ordinaryTypes, insertionDeadline);
                insertionStats = priorityBoards.insertionStatistics;
                insertionStats.reservedOrdinaryInitialMs = reserve;
                insertionStats.ordinaryAreaLowerBound = areaBound;
                times[2] = PackingDeadline.nowMillis() - start;
                insertionStats.elapsedMs = times[2];
                insertionStats.insertionLimitMs = Math.max(0L, insertionDeadline - start);
                if (PackingDeadline.nowMillis() >= insertionDeadline && reserve > 0) {
                    insertionStats.stopReason = "ordinary_initial_time_reserved";
                }
                budget.expired("ordinary_insertion");
            }
        }

        if (hasOrdinary && !budget.expired("ordinary_initial")) {
            Instance ordinaryInstance;
            if (priorityBoxes.isEmpty()) {
                ordinaryInstance = new Instance(new ArrayList<>(allBoxes), container);
            } else {
                ordinaryInstance = createRemainingInstance(mixedInstance, priorityBoards.unplacedCounts,
                        ordinaryTypes, container);
            }
            if (ordinaryInstance != null) {
                long start = PackingDeadline.nowMillis();
                System.out.println("Stage: ordinary_initial");
                ordinaryBoards = solveNewBoards(ordinaryInstance, budget.deadlineMillis());
                times[3] = PackingDeadline.nowMillis() - start;
                ordinaryStats = RepackStatistics.notRun("global_time_limit_reached");
                if (!budget.expired("ordinary_initial")) {
                    requireAllWorkpiecesPlaced(ordinaryBoards, ordinaryInstance, "ordinary packing");
                    start = PackingDeadline.nowMillis();
                    System.out.println("Stage: ordinary_optimization");
                    ordinaryBoards = mixedOptimization
                            ? GlobalRepackOptimizer.optimizeMixedUntil(ordinaryInstance, ordinaryBoards,
                                    budget.deadlineMillis(), PackingConvergenceRecorder.ORDINARY)
                            : GlobalRepackOptimizer.optimizeUntil(ordinaryInstance, ordinaryBoards,
                                    budget.deadlineMillis(), 0, PackingConvergenceRecorder.ORDINARY);
                    times[4] = PackingDeadline.nowMillis() - start;
                    ordinaryStats = ordinaryBoards.repackStatistics;
                    budget.expired("ordinary_optimization");
                }
            }
        }
        ExecutionResult result = finishResult(allBoxes, originalCounts, priorityBoards, ordinaryBoards, priorityStats,
                ordinaryStats, times, priorityQuota, budget);
        result.insertionStatistics = insertionStats;
        result.priorityAllocationLowerBound = totalAllocationBound == null ? null : priorityAllocationBound;
        result.totalAllocationLowerBound = totalAllocationBound;
        result.allocationLowerBoundTimeMs = allocationTime;
        return result;
    }

    /** 面积下界只用于估计未来初排成本，不当作额外板数或完整解保证。 */
    private static long ordinaryAreaLowerBound(List<Box> boxes, Container container) {
        double area = 0;
        for (Box box : boxes) if (!isPriorityBox(box)) area += box.volume * box.count;
        return (long) Math.ceil(area / ((double) container.length * container.width));
    }

    static long ordinaryInitialReserveMs(long remainingMs, long areaBound) {
        if (remainingMs <= 0 || areaBound <= 0) return 0;
        double estimate = areaBound * (double) PackingRuntimeConfig.initialBoardTimeMs()
                * PackingRuntimeConfig.ORDINARY_INITIAL_RESERVE_FACTOR;
        return Math.min(remainingMs, (long) Math.ceil(estimate));
    }

    /** 下界均对应固定 NFP 组块的外接矩形，按副本数量和逐件允许方向计算。 */
    static long priorityStageBudgetMs(long totalMs, long priorityBound, long totalBound) {
        if (totalMs <= 0 || priorityBound <= 0 || totalBound <= 0) {
            return 0;
        }
        // 不同下界松紧程度可能造成 LBp > LBall；配额最多为完整预算。
        return (long) (totalMs * Math.min(1.0, (double) priorityBound / totalBound));
    }

    /** 优先/普通初排保留单板一秒搜索上限，同时继承案例的全局截止时间。 */
    private static ExecutionResult solveNewBoards(Instance instance, long deadlineMillis) {
        BeamSearch search = new BeamSearch(createSpaceManager(instance), instance);
        long boardArea = (long) instance.length * instance.width;
        int minCon = boardArea <= 0 ? 0 : (int) (instance.totalBoxVolume / boardArea);
        System.out.printf(Locale.ROOT,
                "Initial-packing policy: shared global deadline; per-board search budget=%.3fs.%n",
                PackingRuntimeConfig.initialBoardTimeMs() / 1000.0);
        ExecutionResult result = search.solveUntil(deadlineMillis, minCon,
                PackingRuntimeConfig.initialMaxBeamWidth(), PackingRuntimeConfig.initialBoardTimeMs());
        result.setAvgUtilization();
        return result;
    }

    /** 统一汇总完整/部分结果。超时未排件不抛完整性异常，也不冒充有效完整解。 */
    private static ExecutionResult finishResult(List<Box> boxes, Map<Box, Integer> originalCounts,
                                                ExecutionResult priority, ExecutionResult ordinary,
                                                RepackStatistics priorityStats, RepackStatistics ordinaryStats,
                                                long[] times, long priorityQuota, PackingDeadline budget) {
        ExecutionResult result = emptyResult();
        if (priority != null) {
            result.solutions.addAll(priority.solutions);
            result.boardStates.addAll(priority.boardStates);
            result.priorityBoardCount = priority.solutions.size();
        }
        if (ordinary != null) {
            result.solutions.addAll(ordinary.solutions);
            result.boardStates.addAll(ordinary.boardStates);
            result.ordinaryBoardCount = ordinary.solutions.size();
        }
        Map<Box, Integer> placed = new IdentityHashMap<>();
        for (Solution board : result.solutions) {
            for (PlacedCuboid piece : board.getPlacedCuboid()) {
                placed.merge(piece.box, 1, Integer::sum);
            }
        }
        result.unplacedCounts = new int[boxes.size()];
        int remaining = 0;
        for (int i = 0; i < boxes.size(); i++) {
            Box box = boxes.get(i);
            box.count = originalCounts.get(box);
            int count = box.count - placed.getOrDefault(box, 0);
            if (count < 0) {
                throw new IllegalStateException("A workpiece was placed more than its input quantity.");
            }
            result.unplacedCounts[i] = count;
            remaining += count;
            if (count > 0) {
                result.unplacedBoxes.add(box);
                result.unplacedBoxesVol += box.volume * count;
            }
        }
        result.complete = remaining == 0;
        result.timedOut = !budget.timeoutStage().isEmpty();
        result.timeoutStage = budget.timeoutStage();
        if (!result.complete && !result.timedOut) {
            throw new IllegalStateException("Packing returned an incomplete result before the global deadline.");
        }
        result.prioritySolveTimeMs = times[0];
        result.priorityOptimizeTimeMs = times[1];
        result.ordinaryInsertionTimeMs = times[2];
        result.ordinarySolveTimeMs = times[3];
        result.ordinaryOptimizeTimeMs = times[4];
        result.initialPackingTimeMs = times[0] + times[3];
        result.totalSolveTimeMs = times[1] + times[4];
        result.totalPackingTimeMs = budget.elapsedMs();
        result.packingTimeLimitMs = budget.limitMs();
        result.priorityStageBudgetMs = priorityQuota;
        result.priorityRepackStatistics = priorityStats;
        result.ordinaryRepackStatistics = ordinaryStats;
        if (result.timedOut) {
            PackingConvergenceRecorder.skipped(PackingConvergenceRecorder.PRIORITY,
                    "not_started_before_global_timeout");
            PackingConvergenceRecorder.skipped(PackingConvergenceRecorder.ORDINARY,
                    "not_started_before_global_timeout");
        }
        result.setAvgUtilization();
        return result;
    }

    private static List<Box> collectBoxes(List<Instance> instances) {
        List<Box> boxes = new ArrayList<>();
        for (Instance instance : instances) {
            if (instance == null || instance.boxes == null) {
                continue;
            }
            boxes.addAll(Arrays.asList(instance.boxes));
        }
        return boxes;
    }

    /** 找到第一个有效 Instance，避免输入列表中偶然存在 null 时启动失败。 */
    private static Instance findFirstInstance(List<Instance> instances) {
        for (Instance instance : instances) {
            if (instance != null) {
                return instance;
            }
        }
        return null;
    }

    /**
     * 统计矩形化后的实际工件数量，而不是 Box 类型数量。
     * Box.count 可能代表同一矩形类型的多个工件，时间比例必须按工件数计算。
     */
    private static long countWorkpieces(List<Box> boxes) {
        long count = 0;
        for (Box box : boxes) {
            if (box != null) {
                count += Math.max(0, box.count);
            }
        }
        return count;
    }

    /**
     * 只对已经通过输入尺寸校验、实际进入 Instance 的工件做完整性校验。
     * 尺寸违规工件在 ProblemLoader 中已写入 notOptimize.csv，因而不在这里计数。
     */
    private static void requireAllWorkpiecesPlaced(ExecutionResult result,
                                                   Instance instance,
                                                   String phase) {
        if (result == null || instance == null || result.unplacedCounts == null) {
            throw new IllegalStateException("Cannot verify complete workpiece placement after " + phase + ".");
        }

        long remainingCount = 0;
        int countLength = Math.min(instance.boxes.length, result.unplacedCounts.length);
        for (int index = 0; index < countLength; index++) {
            remainingCount += Math.max(0, result.unplacedCounts[index]);
        }
        if (result.unplacedCounts.length < instance.boxes.length) {
            for (int index = result.unplacedCounts.length; index < instance.boxes.length; index++) {
                remainingCount += Math.max(0, instance.boxes[index].count);
            }
        }
        if (remainingCount > 0) {
            throw new IllegalStateException(
                    "Packing left " + remainingCount + " size-valid workpiece(s) unplaced after " + phase + ".");
        }
    }

    private static void validateSameBoardSize(List<Instance> instances,
                                              Instance firstInstance) {
        for (Instance instance : instances) {
            if (instance == null) {
                continue;
            }
            if (instance.length != firstInstance.length
                    || instance.width != firstInstance.width) {
                throw new IllegalArgumentException(
                        "Priority and ordinary items must use the same board size.");
            }
        }
    }

    private static boolean[] buildOrdinaryTypeMask(Instance instance) {
        boolean[] ordinaryTypes = new boolean[instance.boxes.length];
        for (int i = 0; i < instance.boxes.length; i++) {
            ordinaryTypes[i] = !isPriorityBox(instance.boxes[i]);
        }
        return ordinaryTypes;
    }

    private static boolean isPriorityBox(Box box) {
        return PRIORITY_COLOR.equals(box.color)
                || "true".equalsIgnoreCase(box.color);
    }

    private static SpaceManager createSpaceManager(Instance instance) {
        Comparator<Space> comparator = SpaceComparator.getSpaceComparator(instance, 1);
        return new SpaceManager(comparator);
    }

    private static Instance createRemainingInstance(Instance mixedInstance,
                                                     int[] remainingCounts,
                                                     boolean[] ordinaryTypes,
                                                     Container container) {
        if (remainingCounts == null) {
            return null;
        }

        List<Box> remainingBoxes = new ArrayList<>();
        for (int i = 0; i < mixedInstance.boxes.length; i++) {
            if (!ordinaryTypes[i] || remainingCounts[i] <= 0) {
                continue;
            }

            // 继续复用原 Box，使最终输出仍能找到对应的 NFP Block ID。
            // count 只表示这一阶段还需要排多少个，不会改变几何属性。
            Box box = mixedInstance.boxes[i];
            box.count = remainingCounts[i];
            remainingBoxes.add(box);
        }

        if (remainingBoxes.isEmpty()) {
            return null;
        }
        return new Instance(new ArrayList<>(remainingBoxes), container);
    }

    private static ExecutionResult emptyResult() {
        ExecutionResult result = new ExecutionResult();
        result.unplacedBoxes = new ArrayList<>();
        result.unplacedCounts = new int[0];
        return result;
    }
}
