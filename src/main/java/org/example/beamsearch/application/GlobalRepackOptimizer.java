package org.example.beamsearch.application;

import org.example.beamsearch.algo.BeamSearch;
import org.example.beamsearch.common.BoardStateSnapshot;
import org.example.beamsearch.common.Box;
import org.example.beamsearch.common.ExecutionResult;
import org.example.beamsearch.common.Instance;
import org.example.beamsearch.common.PlacedCuboid;
import org.example.beamsearch.common.RepackStatistics;
import org.example.beamsearch.common.Solution;
import org.example.beamsearch.common.Space;
import org.example.beamsearch.common.SpaceComparator;
import org.example.beamsearch.spacemanager.SpaceManager;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.IdentityHashMap;
import java.util.Random;

/**
 * 对一个独立排样阶段的结果执行全局重排优化。
 *
 * <p>BeamSearch.solve() 主要负责逐板生成可行解，真正的跨板材合并由
 * BeamSearch.ImproveByRepack() 完成。本类把这两步之间的状态维护集中起来：</p>
 *
 * <ul>
 *     <li>调用已有的跨板材重排逻辑；</li>
 *     <li>将重排产生的 Box 副本重新绑定到当前 Instance 的 Box；</li>
 *     <li>重新计算未排数量；</li>
 *     <li>根据新的布局重新生成剩余空间快照。</li>
 * </ul>
 *
 * <p>调用方应当对一个独立阶段使用本类。优先件阶段和普通件新板阶段
 * 可以分别优化，但不能把已经包含优先件的混合板材交给这里重排。</p>
 */
public final class GlobalRepackOptimizer {

    private GlobalRepackOptimizer() {
    }

    /**
     * 优化一个独立排样阶段的板材数量。
     *
     * @param instance 当前阶段使用的 Instance
     * @param result 当前阶段的逐板排样结果
     * @param timeLimitMs 调度器分配给本阶段的时间，单位为毫秒
     * @return 优化并重新建立状态快照后的结果
     */
    public static ExecutionResult optimize(Instance instance,
                                            ExecutionResult result,
                                            long timeLimitMs) {
        return optimize(instance, result, timeLimitMs, 0);
    }

    /** 下界对应调用方提供的完整独立物品集合；0 保留不启用下界的兼容入口。 */
    public static ExecutionResult optimize(Instance instance,
                                            ExecutionResult result,
                                            long timeLimitMs,
                                            int lowerBound) {
        return optimize(instance, result, timeLimitMs, lowerBound, null);
    }

    /** 混排调用方显式标记阶段；未开启案例记录器时仍完全沿用原求解流程。 */
    public static ExecutionResult optimize(Instance instance,
                                            ExecutionResult result,
                                            long timeLimitMs,
                                            int lowerBound,
                                            String progressStage) {
        long now = PackingDeadline.nowMillis();
        long duration = Math.max(0L, timeLimitMs);
        long deadline = duration >= Long.MAX_VALUE - now ? Long.MAX_VALUE : now + duration;
        return optimizeUntil(instance, result, deadline, lowerBound, progressStage);
    }

    /** 绝对截止时间覆盖规范化、重排和阶段整理，不因进入子方法重新分配预算。 */
    public static ExecutionResult optimizeUntil(Instance instance, ExecutionResult result,
                                                long deadlineMillis, int lowerBound, String progressStage) {
        return optimizeUntil(instance, result, deadlineMillis, lowerBound, progressStage, false, false);
    }

    /** 仅混排协调器显式调用；不借助统计开关、颜色或物品形状判断求解路线。 */
    public static ExecutionResult optimizeMixedUntil(Instance instance, ExecutionResult result,
                                                     long deadlineMillis, String progressStage) {
        return optimizeUntil(instance, result, deadlineMillis, 0, progressStage, true, false);
    }

    /** 只用于仍有普通件待排的混排优先阶段；提前退出后共享预算自动留给后续步骤。 */
    public static ExecutionResult optimizeMixedPriorityUntil(Instance instance, ExecutionResult result,
                                                             long deadlineMillis, String progressStage) {
        return optimizeUntil(instance, result, deadlineMillis, 0, progressStage, true, true);
    }

    private static ExecutionResult optimizeUntil(Instance instance, ExecutionResult result,
                                                 long deadlineMillis, int lowerBound, String progressStage,
                                                 boolean mixedOptimization, boolean priorityBatchStopping) {
        long timeLimitMs = Math.max(0L, deadlineMillis - PackingDeadline.nowMillis());
        if (lowerBound < 0) {
            throw new IllegalArgumentException("Lower bound must be nonnegative.");
        }
        if (instance == null || result == null) {
            return result;
        }

        long startNanos = System.nanoTime();
        RepackStatistics statistics = new RepackStatistics();
        statistics.mixedAdaptive = mixedOptimization;
        statistics.priorityBatchStopping = priorityBatchStopping;
        statistics.requestedTimeLimitMs = Math.max(0L, timeLimitMs);

        // solve() 生成的 Box 通常已经是原对象，但重排过程中会使用 Box.copy()。
        // 先统一一次，保证重排和后续快照都使用同一组工件定义。
        normalizeResult(instance, result);

        int boardCountBefore = result.solutions.size();
        statistics.boardCountBefore = boardCountBefore;
        if (lowerBound > 0) {
            validateBoundedResult(instance, result, lowerBound);
        }
        PackingConvergenceRecorder.Stage progress =
                PackingConvergenceRecorder.startStage(progressStage, instance, result);
        if (lowerBound > 0 && boardCountBefore == lowerBound) {
            statistics.stopReason = "lower_bound_reached_before_optimization";
            System.out.println("Packing lower bound reached before optimization: " + lowerBound + " boards.");
        } else if (boardCountBefore >= 2 && PackingDeadline.nowMillis() < deadlineMillis) {
            Comparator<Space> comparator = SpaceComparator.getSpaceComparator(instance, 1);
            SpaceManager spaceManager = new SpaceManager(comparator);
            BeamSearch beamSearch = new BeamSearch(spaceManager, instance);

            // ImproveByRepack() 接收秒数。这里严格使用调度器传入的预算，
            // 不能再人为增加最小时间，否则会突破全局截止时间。
            double repackTimeSeconds = Math.max(0L, deadlineMillis - PackingDeadline.nowMillis()) / 1000.0;
            System.out.println("Start global repack optimization for "
                    + boardCountBefore + " boards, time=" + repackTimeSeconds + "s.");

            // 固定随机种子，保证同一输入下的重排顺序可复现。
            ExecutionResult optimized = mixedOptimization
                    ? beamSearch.improveMixedByRepack(result, new Random(1L), progress, deadlineMillis, priorityBatchStopping)
                    : beamSearch.ImproveByRepack(
                    result,
                    repackTimeSeconds,
                    new Random(1L),
                    lowerBound,
                    progress,
                    deadlineMillis);
            if (optimized != null) {
                result = optimized;
            }
            statistics = beamSearch.getLastRepackStatistics();

            System.out.println("Global repack result: "
                    + boardCountBefore + " -> " + result.solutions.size() + " boards.");
        } else {
            statistics.stopReason = boardCountBefore < 2
                    ? "insufficient_boards"
                    : "non_positive_time_limit";
        }

        // 结束点在状态整理前采集；CSV 延迟到整个案例退出后写出。
        if (progress != null) {
            progress.finish(result, statistics);
        }

        // ImproveByRepack() 可能替换 Solution 和 PlacedCuboid，旧 boardStates
        // 已经不再对应当前布局，必须在阶段边界重新建立。
        normalizeResult(instance, result);
        if (lowerBound > 0) {
            validateBoundedResult(instance, result, lowerBound);
        }
        rebuildBoardStates(instance, result);
        result.setAvgUtilization();
        statistics.boardCountBefore = boardCountBefore;
        statistics.boardCountAfter = result.solutions.size();
        statistics.elapsedTimeMs = elapsedMillis(startNanos);
        result.repackStatistics = statistics;
        return result;
    }

    /** 下界相等只能为完整合法的阶段解证明板数最优；纯矩形和混排阶段共用该校验。 */
    private static void validateBoundedResult(Instance instance, ExecutionResult result, int lowerBound) {
        if (result.solutions.size() < lowerBound) {
            throw new IllegalStateException("Packing lower bound exceeds the feasible board count.");
        }
        IdentityHashMap<Box, Integer> indices = new IdentityHashMap<>();
        int[] placed = new int[instance.boxes.length];
        for (int i = 0; i < instance.boxes.length; i++) {
            indices.put(instance.boxes[i], i);
        }
        for (Solution solution : result.solutions) {
            ArrayList<PlacedCuboid> pieces = solution.getPlacedCuboid();
            for (int i = 0; i < pieces.size(); i++) {
                PlacedCuboid piece = pieces.get(i);
                Integer index = indices.get(piece.box);
                if (index == null) {
                    throw new IllegalStateException("Unknown rectangle in lower-bound packing result.");
                }
                placed[index]++;
                boolean validOrientation = false;
                for (int[] variation : piece.box.variation) {
                    validOrientation |= piece.length == variation[1] && piece.width == variation[0];
                }
                if (!validOrientation || piece.length <= 0 || piece.width <= 0 || piece.x < 0 || piece.y < 0
                        || (long) piece.x + piece.length > instance.length
                        || (long) piece.y + piece.width > instance.width) {
                    throw new IllegalStateException("Invalid rectangle geometry in lower-bound packing result.");
                }
                for (int j = 0; j < i; j++) {
                    PlacedCuboid other = pieces.get(j);
                    if (piece.x < (long) other.x + other.length && other.x < (long) piece.x + piece.length
                            && piece.y < (long) other.y + other.width && other.y < (long) piece.y + piece.width) {
                        throw new IllegalStateException("Overlapping rectangles in lower-bound packing result.");
                    }
                }
            }
        }
        for (int i = 0; i < placed.length; i++) {
            if (placed[i] != instance.boxes[i].count) {
                throw new IllegalStateException("Incomplete or duplicate rectangles in lower-bound packing result.");
            }
        }
    }

    /** 使用单调时钟记录监控耗时，不影响全局重排的既有时间判断。 */
    private static long elapsedMillis(long startNanos) {
        return Math.max(0L, (System.nanoTime() - startNanos) / 1_000_000L);
    }

    /**
     * 将重排过程中创建的 Box 副本绑定回当前阶段的原始 Box，并重算未排数量。
     */
    private static void normalizeResult(Instance instance, ExecutionResult result) {
        int[] placedCounts = new int[instance.boxes.length];

        for (Solution solution : result.solutions) {
            for (PlacedCuboid placedCuboid : solution.getPlacedCuboid()) {
                if (placedCuboid.box == null) {
                    continue;
                }
                Box canonicalBox = findCanonicalBox(instance, placedCuboid.box);
                placedCuboid.box = canonicalBox;

                int boxIndex = findBoxIndex(instance, canonicalBox);
                if (boxIndex >= 0) {
                    placedCounts[boxIndex]++;
                }
            }
        }

        result.unplacedCounts = new int[instance.boxes.length];
        result.unplacedBoxes = new ArrayList<>();
        result.unplacedBoxesVol = 0;

        for (int i = 0; i < instance.boxes.length; i++) {
            int remaining = instance.boxes[i].count - placedCounts[i];
            result.unplacedCounts[i] = Math.max(0, remaining);
            if (remaining > 0) {
                result.unplacedBoxes.add(instance.boxes[i]);
                result.unplacedBoxesVol += instance.boxes[i].volume * remaining;
            }
        }

        if (!result.solutions.isEmpty()) {
            result.solution = result.solutions.get(result.solutions.size() - 1);
        }
    }

    /**
     * 根据优化后的 Solution 重新计算每张板材的几何剩余空间。
     */
    private static void rebuildBoardStates(Instance instance,
                                           ExecutionResult result) {
        result.boardStates.clear();
        for (Solution solution : result.solutions) {
            ArrayList<Space> remainingSpaces = SpaceManager.calculateResidualSpaces(
                    instance.length,
                    instance.width,
                    solution.getPlacedCuboid());
            result.boardStates.add(new BoardStateSnapshot(
                    solution.getPlacedCuboid(),
                    remainingSpaces));
        }
    }

    /** 优先使用对象引用匹配，重排后的副本再使用稳定字段匹配。 */
    private static Box findCanonicalBox(Instance instance, Box sourceBox) {
        if (sourceBox == null) {
            return null;
        }

        for (Box box : instance.boxes) {
            if (box == sourceBox) {
                return box;
            }
        }

        for (Box box : instance.boxes) {
            if (sameBoxDefinition(box, sourceBox)) {
                return box;
            }
        }
        return sourceBox;
    }

    private static boolean sameBoxDefinition(Box left, Box right) {
        if (!sameText(left.color, right.color)) {
            return false;
        }

        boolean sameShape = Double.compare(left.length, right.length) == 0
                && Double.compare(left.width, right.width) == 0;
        if (!sameShape) {
            return false;
        }

        if (hasText(left.id) && hasText(right.id)) {
            return left.id.equals(right.id);
        }
        if (hasText(left.name) && hasText(right.name)) {
            return left.name.equals(right.name);
        }
        return left.typeNum == right.typeNum;
    }

    private static int findBoxIndex(Instance instance, Box targetBox) {
        for (int i = 0; i < instance.boxes.length; i++) {
            if (instance.boxes[i] == targetBox) {
                return i;
            }
        }
        return -1;
    }

    private static boolean hasText(String value) {
        return value != null && !value.isEmpty();
    }

    private static boolean sameText(String left, String right) {
        if (left == null) {
            return right == null;
        }
        return left.equals(right);
    }
}
