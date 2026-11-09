package org.example.beamsearch.common;

/**
 * 一次全局重排优化的轻量监控数据。
 *
 * <p>该对象只记录计数、时间和停止原因，不参与任何搜索决策，因此不会改变
 * BeamSearch 的排样结果或时间预算。</p>
 */
public final class RepackStatistics {

    /** 是否真正进入了 ImproveByRepack。 */
    public boolean executed;
    /** 未执行时的明确原因；执行完成时为实际停止原因。 */
    public String stopReason = "not_started";
    /** 调度器传入的本阶段时间上限，单位为毫秒。 */
    public long requestedTimeLimitMs;
    /** 本阶段实际墙钟耗时，单位为毫秒。 */
    public long elapsedTimeMs;
    /** 重排前后的板材数量。 */
    public int boardCountBefore;
    public int boardCountAfter;
    /** 混排当前阶段的逐件旋转下界；纯矩形整案例下界仍由 rectangleLowerBound 单独记录。 */
    public StageLowerBound stageLowerBound;
    /** 外层重排循环次数及其中完成的无减板扫描轮数。 */
    public long outerLoopIterations;
    public int noImprovementSweeps;
    /** 被选为待移出板材的次数，以及生成的板材组合候选数量。 */
    public long candidateBoardAttempts;
    public long pairCandidatesGenerated;
    /** 生成组合候选与执行组合重排的累计耗时，单位为毫秒。 */
    public long pairGenerationTimeMs;
    public long pairRepackTimeMs;
    /** 严格改进的组合重排累计耗时，以及单次组合重排的最长耗时。 */
    public long successfulPairRepackTimeMs;
    public long longestPairRepackTimeMs;
    /** 实际执行的组合重排次数及其中产生严格改进的次数。 */
    public long pairRepackAttempts;
    public long successfulPairRepackAttempts;
    /** 未减板时重建单张板材的次数及累计耗时，单位为毫秒。 */
    public long sameBoardRebuildAttempts;
    public long sameBoardRebuildTimeMs;
    /** 成功减少板材数量的次数。 */
    public long boardReductions;
    /** 邻域扩张、减板后恢复次数及本次使用过的最大接收板数。 */
    public long neighborhoodExpansions;
    public long neighborhoodResets;
    public int maxReceiverCount;
    /** 三板统计单独记录，保留原一两板指标供 Agent 对比。 */
    public long tripleCandidatesGenerated;
    public long tripleRepackAttempts;
    public long tripleRepackTimeMs;
    public long tripleBoardReductions;
    /** 部分搬运必须在残余单板重建成功后计为提交。 */
    public long committedPartialTransfers;
    public long rejectedPartialTransfers;
    /** 是否因达到本阶段时间上限退出。 */
    public boolean timeLimitReached;
    /** 以下仅由混排新调度器填写；原纯矩形统计及搜索逻辑保留。 */
    public boolean mixedAdaptive;
    public long firstLargeNeighborhoodTimeMs = -1;
    public long firstBoardReductionTimeMs = -1;
    public long lastBestImprovementTimeMs;
    public long donorSliceExpirations;
    public long bestCompleteImprovements;
    public long incumbentRestorations;
    public int largestReceiverPool;
    public double finalLargeTimeShare;
    /** 优先阶段专用的批次停止监控；内部时间为毫秒，输出换算为秒。 */
    public boolean priorityBatchStopping;
    public long priorityBatchDurationMs;
    public long priorityCompletedBatches;
    public int priorityNoGainBatches;
    public int priorityDistinctDonors;

    /** 创建一个明确标识为未执行的统计对象。 */
    public static RepackStatistics notRun(String reason) {
        RepackStatistics statistics = new RepackStatistics();
        statistics.stopReason = reason == null || reason.isBlank() ? "not_run" : reason;
        return statistics;
    }
}
