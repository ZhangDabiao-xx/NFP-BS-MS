package org.example.beamsearch.algo;

import org.example.beamsearch.common.RepackStatistics;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** 批次只由可控时间和历史最好完整解驱动，不依赖机器速度或完整板材扫描。 */
class PriorityBatchStopTest {
    @Test
    void stopsAfterThreeUnproductiveBatchesOnlyAfterMinimumExploration() {
        RepackStatistics stats = new RepackStatistics();
        PriorityBatchStop stop = new PriorityBatchStop(0, 10000, 50, 49.5, stats);
        stop.visited(0);
        stop.visited(1);
        stop.observe(1500, 50, 49.5);
        assertEquals(3, stats.priorityNoGainBatches);
        assertFalse(stop.canStop(50, true, true));
        stop.visited(2);
        assertFalse(stop.canStop(50, true, false), "不能在没有试探大邻域时提前退出。");
        assertTrue(stop.canStop(50, true, true));
        assertEquals(0, stats.noImprovementSweeps);
    }

    @Test
    void smallGainsAccumulateAndOnlyMeaningfulCompleteGainRenewsTheWindow() {
        RepackStatistics stats = new RepackStatistics();
        PriorityBatchStop stop = new PriorityBatchStop(0, 10000, 20, 19.9, stats);
        stop.observe(500, 20, 19.8996);
        stop.observe(1000, 20, 19.8992);
        assertEquals(2, stats.priorityNoGainBatches);
        stop.observe(1500, 20, 19.8988);
        assertEquals(0, stats.priorityNoGainBatches);
        stop.observe(2000, 20, 19.8988);
        assertEquals(1, stats.priorityNoGainBatches);
    }

    @Test
    void reductionResetsStagnationAndRequiresCoverageForTheNewBoardIndices() {
        RepackStatistics stats = new RepackStatistics();
        PriorityBatchStop stop = new PriorityBatchStop(0, 10000, 4, 3.7, stats);
        for (int i = 0; i < 3; i++) stop.visited(i);
        stop.observe(1500, 4, 3.7);
        assertTrue(stop.canStop(4, true, true));
        stop.observe(1600, 3, 2.9);
        assertEquals(0, stats.priorityNoGainBatches);
        assertEquals(0, stats.priorityDistinctDonors);
        stop.observe(3100, 3, 2.9);
        assertFalse(stop.canStop(3, true, true));
        for (int i = 0; i < 3; i++) stop.visited(i);
        assertTrue(stop.canStop(3, true, false), "三张板无三接收板邻域，不应要求不可能的试探。");
    }

    @Test
    void batchDurationIsCappedByTheActualPriorityOptimizationBudget() {
        for (long[] pair : new long[][]{{100,100},{10000,500},{30000,1500},{160000,3000}}) {
            RepackStatistics stats = new RepackStatistics();
            new PriorityBatchStop(0, pair[0], 4, 3.5, stats);
            assertEquals(pair[1], stats.priorityBatchDurationMs);
        }
    }
}
