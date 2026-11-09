package org.example.beamsearch.algo;

import org.example.beamsearch.application.MixedRepackConfig;
import org.example.beamsearch.common.RepackStatistics;

import java.util.HashSet;
import java.util.Set;

/** 优先优化的短批次收益判据。只观察历史最好完整解，局部搬运成功不会单独续期。 */
final class PriorityBatchStop {
    private final RepackStatistics stats;
    private final Set<Integer> donors = new HashSet<>();
    private final long batchMs;
    private long checkpoint;
    private int anchorBoards;
    private double anchorEquivalent;

    PriorityBatchStop(long start, long budget, int boards, double equivalent, RepackStatistics stats) {
        this.stats = stats;
        checkpoint = start;
        anchorBoards = boards;
        anchorEquivalent = equivalent;
        batchMs = Math.max(1, Math.min(budget,
                Math.max(MixedRepackConfig.milliseconds(MixedRepackConfig.PRIORITY_MIN_BATCH_SECONDS),
                        Math.min(MixedRepackConfig.milliseconds(MixedRepackConfig.PRIORITY_MAX_BATCH_SECONDS),
                                (long) (budget * MixedRepackConfig.PRIORITY_BATCH_BUDGET_FRACTION)))));
        stats.priorityBatchStopping = true;
        stats.priorityBatchDurationMs = batchMs;
    }

    void visited(int donor) {
        donors.add(donor);
        stats.priorityDistinctDonors = donors.size();
    }

    /** 每次局部搜索后即可检查；跨过时间批次不需要等待板材完整扫描。 */
    void observe(long now, int boards, double equivalent) {
        boolean fewer = boards < anchorBoards;
        boolean gain = fewer || (boards == anchorBoards
                && anchorEquivalent - equivalent >= MixedRepackConfig.PRIORITY_SIGNIFICANT_EQUIVALENT_GAIN);
        long batches = Math.max(0L, now - checkpoint) / batchMs;
        if (gain) {
            anchorBoards = boards;
            anchorEquivalent = equivalent;
            stats.priorityNoGainBatches = 0;
            // 有效改善开启新观察窗口；不把刚改善之前的时间误算为无收益。
            checkpoint = now;
            if (fewer) { donors.clear(); stats.priorityDistinctDonors = 0; }
        } else if (batches > 0) {
            stats.priorityNoGainBatches = (int) Math.min(Integer.MAX_VALUE,
                    (long) stats.priorityNoGainBatches + batches);
            checkpoint += batches * batchMs;
        }
        stats.priorityCompletedBatches += batches;
    }

    boolean stalled() {
        return stats.priorityNoGainBatches >= MixedRepackConfig.PRIORITY_MAX_NO_GAIN_BATCHES;
    }

    boolean canStop(int boards, boolean smallTried, boolean largeTried) {
        int requiredDonors = Math.min(boards, MixedRepackConfig.PRIORITY_MIN_DISTINCT_DONORS);
        return stalled() && donors.size() >= requiredDonors && smallTried && (boards < 4 || largeTried);
    }
}
