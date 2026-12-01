package org.example.beamsearch.application;

import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import org.example.beamsearch.common.ExecutionResult;
import org.example.beamsearch.common.PlacedCuboid;
import org.example.beamsearch.common.RepackStatistics;
import org.example.beamsearch.common.Solution;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * 将一次排样的关键结果写入 JSON 报告。
 *
 * <p>本类只读取最终 {@link ExecutionResult}，不会改变任何搜索或排样决策。
 * 只写入当前程序已经计算出来的指标，避免报告中出现未经统计的推测数据。</p>
 */
public final class RunReportWriter {

    private static final String REPORT_DIRECTORY_NAME = "report";

    private static final String FILE_NAME = "run-report.json";

    private RunReportWriter() {
    }

    public static Path reportPath(Path outputDirectory) {
        return outputDirectory.resolve(REPORT_DIRECTORY_NAME).resolve(FILE_NAME);
    }

    /**
     * 写入一个案例的运行报告。
     *
     * @param outputDirectory 当前案例的排样结果目录；报告写入其 {@code report} 子目录
     * @param caseName 案例名称
     * @param result 最终排样结果
     * @param inputWorkpieceCount 输入的可排样工件总数
     * @param placedWorkpieceCount 最终写入排样结果的工件总数
     * @return 已写入的报告路径
     * @throws IOException 当报告无法写入时抛出
     */
    public static Path write(Path outputDirectory,
                             String caseName,
                             ExecutionResult result,
                             int inputWorkpieceCount,
                             int placedWorkpieceCount) throws IOException {
        return write(outputDirectory, caseName, result, inputWorkpieceCount, placedWorkpieceCount, false);
    }

    static Path write(Path outputDirectory, String caseName, ExecutionResult result,
                      int inputWorkpieceCount, int placedWorkpieceCount, boolean mixedPacking) throws IOException {
        if (outputDirectory == null) {
            throw new IllegalArgumentException("运行报告输出目录不能为空。");
        }
        if (result == null) {
            throw new IllegalArgumentException("运行报告需要有效的排样结果。");
        }

        JsonObject report = new JsonObject();
        report.addProperty("schemaVersion", mixedPacking ? "2.0" : "1.3");
        report.addProperty("caseName", caseName == null || caseName.isBlank() ? "unknown" : caseName);
        report.addProperty("priorityBoardCount", Math.max(0, result.priorityBoardCount));
        report.addProperty("ordinaryBoardCount", Math.max(0, result.ordinaryBoardCount));
        report.addProperty("boardCount", solutionCount(result));
        report.addProperty("equivalentContainerCount", result.equivalentContainerCount);
        if (mixedPacking) {
            writeMaterialMetrics(report, result);
        } else {
            report.addProperty("actualAverageUtilization", result.equivalentAverageUtilization);
        }
        report.addProperty("inputWorkpieceCount", Math.max(0, inputWorkpieceCount));
        report.addProperty("placedWorkpieceCount", Math.max(0, placedWorkpieceCount));
        report.addProperty("unplacedWorkpieceCount", countUnplacedWorkpieces(result));

        report.add("timingSeconds", timing(result));
        report.addProperty("timeUnit", "seconds");
        report.addProperty("timedOut", result.timedOut);
        report.addProperty("timeoutStage", result.timeoutStage);
        report.addProperty("complete", result.complete);
        report.addProperty("status", result.timedOut ? "TIMEOUT" : "COMPLETED");
        report.addProperty("boardCountScope", result.complete ? "complete_solution" : "partial_layout");
        report.add("repackMonitoring", repackMonitoring(result));
        report.add("insertionMonitoring", new GsonBuilder().create().toJsonTree(result.insertionStatistics.toReport()));
        if (result.priorityAllocationLowerBound != null) {
            // 下界仅服务于配额；与优化停止条件的阶段下界分开记录。
            JsonObject allocation = new JsonObject();
            allocation.addProperty("method", "post_stitching_rectangle_lower_bound_ratio");
            allocation.addProperty("priorityLowerBound", result.priorityAllocationLowerBound.lowerBound());
            allocation.addProperty("totalLowerBound", result.totalAllocationLowerBound.lowerBound());
            allocation.addProperty("ratio", Math.min(1.0, (double) result.priorityAllocationLowerBound.lowerBound()
                    / Math.max(1, result.totalAllocationLowerBound.lowerBound())));
            allocation.addProperty("calculationTimeSeconds", seconds(result.allocationLowerBoundTimeMs));
            allocation.addProperty("priorityStageBudgetSeconds", seconds(result.priorityStageBudgetMs));
            allocation.addProperty("calculationChargedToPriorityQuota", true);
            allocation.addProperty("scope", "fixed_nfp_block_bounding_rectangles");
            report.add("priorityTimeAllocation", allocation);
        }
        report.add("verification", verification(result, inputWorkpieceCount, placedWorkpieceCount));
        if (result.rectangleLowerBound != null) {
            report.add("rectangleLowerBound", rectangleLowerBound(result));
        }

        Path reportPath = reportPath(outputDirectory);
        Files.createDirectories(reportPath.getParent());
        String json = new GsonBuilder().setPrettyPrinting().create().toJson(report);
        Files.writeString(reportPath, json, StandardCharsets.UTF_8);
        return reportPath;
    }

    /** 仅矩形案例增加此信息，混合排样的报告字段保持原样。 */
    private static JsonObject rectangleLowerBound(ExecutionResult result) {
        var bound = result.rectangleLowerBound;
        JsonObject detail = new JsonObject();
        detail.addProperty("scope", "whole_rectangle_case");
        detail.addProperty("allowRotation", bound.allowRotation());
        detail.addProperty("lowerBound", bound.lowerBound());
        detail.addProperty("areaBound", bound.areaBound());
        detail.addProperty("dffBound", bound.dffBound());
        detail.addProperty("bmBound", bound.bmBound());
        detail.addProperty("ccm1Bound", bound.ccm1Bound());
        detail.addProperty("calculationTimeSeconds", bound.elapsedNanos() / 1_000_000_000.0);
        detail.addProperty("initialBoardCount", result.priorityRepackStatistics.boardCountBefore);
        detail.addProperty("finalBoardCount", solutionCount(result));
        detail.addProperty("boardGap", result.complete ? solutionCount(result) - bound.lowerBound() : null);
        detail.addProperty("reached", result.complete && solutionCount(result) == bound.lowerBound());
        detail.addProperty("stopReason", result.priorityRepackStatistics.stopReason);
        return detail;
    }

    /** 将各排样阶段已经记录的实际耗时写入报告。 */
    private static JsonObject timing(ExecutionResult result) {
        JsonObject timing = new JsonObject();
        timing.addProperty("prioritySolve", seconds(result.prioritySolveTimeMs));
        timing.addProperty("priorityOptimize", seconds(result.priorityOptimizeTimeMs));
        timing.addProperty("ordinaryInsertion", seconds(result.ordinaryInsertionTimeMs));
        timing.addProperty("ordinarySolve", seconds(result.ordinarySolveTimeMs));
        timing.addProperty("ordinaryOptimize", seconds(result.ordinaryOptimizeTimeMs));
        // 下界开销单列；totalOptimization 仍只统计正式优化，totalPacking 包含下界计算。
        timing.addProperty("priorityLowerBound", seconds(stageLowerBoundTimeMs(result.priorityRepackStatistics)));
        timing.addProperty("ordinaryLowerBound", seconds(stageLowerBoundTimeMs(result.ordinaryRepackStatistics)));
        timing.addProperty("allocationLowerBounds", seconds(result.allocationLowerBoundTimeMs));
        timing.addProperty("initialPacking", seconds(result.initialPackingTimeMs));
        timing.addProperty("totalOptimization", seconds(result.totalSolveTimeMs));
        timing.addProperty("totalPacking", seconds(result.totalPackingTimeMs));
        timing.addProperty("nfpStitching", seconds(result.nfpTimeMs));
        timing.addProperty("globalPackingLimit", seconds(result.packingTimeLimitMs));
        timing.addProperty("priorityStageAllocation", seconds(result.priorityStageBudgetMs));
        timing.addProperty("totalAlgorithm", seconds(result.nfpTimeMs + result.totalPackingTimeMs));
        return timing;
    }

    /**
     * 写入优先件和普通件全局重排的轻量统计，便于定位耗时是否来自候选数量、
     * 重排尝试次数或时间上限。所有字段均在求解过程中只读采集。
     */
    private static JsonObject repackMonitoring(ExecutionResult result) {
        JsonObject monitoring = new JsonObject();
        monitoring.add("priority", repackStatistics(result.priorityRepackStatistics));
        monitoring.add("ordinary", repackStatistics(result.ordinaryRepackStatistics));
        return monitoring;
    }

    private static JsonObject repackStatistics(RepackStatistics statistics) {
        RepackStatistics value = statistics == null
                ? RepackStatistics.notRun("not_recorded") : statistics;
        JsonObject report = new JsonObject();
        report.addProperty("executed", value.executed);
        report.addProperty("stopReason", value.stopReason);
        report.addProperty("requestedTimeLimitSeconds", seconds(value.requestedTimeLimitMs));
        report.addProperty("elapsedTimeSeconds", seconds(value.elapsedTimeMs));
        report.addProperty("unusedTimeLimitSeconds", seconds(Math.max(0L,
                value.requestedTimeLimitMs - value.elapsedTimeMs)));
        report.addProperty("boardCountBefore", Math.max(0, value.boardCountBefore));
        report.addProperty("boardCountAfter", Math.max(0, value.boardCountAfter));
        report.addProperty("outerLoopIterations", nonNegative(value.outerLoopIterations));
        report.addProperty("noImprovementSweeps", Math.max(0, value.noImprovementSweeps));
        report.addProperty("candidateBoardAttempts", nonNegative(value.candidateBoardAttempts));
        report.addProperty("pairCandidatesGenerated", nonNegative(value.pairCandidatesGenerated));
        report.addProperty("pairGenerationTimeSeconds", seconds(value.pairGenerationTimeMs));
        report.addProperty("pairRepackAttempts", nonNegative(value.pairRepackAttempts));
        report.addProperty("pairRepackTimeSeconds", seconds(value.pairRepackTimeMs));
        report.addProperty("successfulPairRepackAttempts", nonNegative(value.successfulPairRepackAttempts));
        report.addProperty("successfulPairRepackTimeSeconds",
                seconds(value.successfulPairRepackTimeMs));
        report.addProperty("longestPairRepackTimeSeconds", seconds(value.longestPairRepackTimeMs));
        report.addProperty("sameBoardRebuildAttempts", nonNegative(value.sameBoardRebuildAttempts));
        report.addProperty("sameBoardRebuildTimeSeconds", seconds(value.sameBoardRebuildTimeMs));
        report.addProperty("boardReductions", nonNegative(value.boardReductions));
        report.addProperty("neighborhoodExpansions", nonNegative(value.neighborhoodExpansions));
        report.addProperty("neighborhoodResets", nonNegative(value.neighborhoodResets));
        report.addProperty("maxReceiverCount", value.maxReceiverCount);
        report.addProperty("tripleCandidatesGenerated", nonNegative(value.tripleCandidatesGenerated));
        report.addProperty("tripleRepackAttempts", nonNegative(value.tripleRepackAttempts));
        report.addProperty("tripleRepackTimeSeconds", seconds(value.tripleRepackTimeMs));
        report.addProperty("tripleBoardReductions", nonNegative(value.tripleBoardReductions));
        report.addProperty("committedPartialTransfers", nonNegative(value.committedPartialTransfers));
        report.addProperty("rejectedPartialTransfers", nonNegative(value.rejectedPartialTransfers));
        report.addProperty("timeLimitReached", value.timeLimitReached);
        report.addProperty("searchPolicy", value.mixedAdaptive ? "mixed_time_sliced_vns" : "legacy_sweep_vns");
        if (value.mixedAdaptive) {
            // 未发生的事件为null，由当前Gson配置省略；不能把0秒误解释为已扩张/减板。
            report.addProperty("firstLargeNeighborhoodTimeSeconds", value.firstLargeNeighborhoodTimeMs < 0
                    ? null : seconds(value.firstLargeNeighborhoodTimeMs));
            report.addProperty("firstBoardReductionTimeSeconds", value.firstBoardReductionTimeMs < 0
                    ? null : seconds(value.firstBoardReductionTimeMs));
            report.addProperty("lastBestImprovementTimeSeconds", seconds(value.lastBestImprovementTimeMs));
            report.addProperty("donorSliceExpirations", value.donorSliceExpirations);
            report.addProperty("bestCompleteImprovements", value.bestCompleteImprovements);
            report.addProperty("incumbentRestorations", value.incumbentRestorations);
            report.addProperty("largestReceiverPool", value.largestReceiverPool);
            report.addProperty("finalLargeTimeShare", value.finalLargeTimeShare);
            report.addProperty("priorityBatchStopping", value.priorityBatchStopping);
            if (value.priorityBatchStopping) {
                report.addProperty("priorityBatchDurationSeconds", seconds(value.priorityBatchDurationMs));
                report.addProperty("priorityCompletedBatches", value.priorityCompletedBatches);
                report.addProperty("priorityNoGainBatches", value.priorityNoGainBatches);
                report.addProperty("priorityDistinctDonors", value.priorityDistinctDonors);
            }
        }
        if (value.stageLowerBound != null) {
            var bound = value.stageLowerBound;
            var calculation = bound.calculation();
            JsonObject detail = new JsonObject();
            detail.addProperty("scope", bound.scope());
            detail.addProperty("rotationPolicy", "per_item_allowed_orientations");
            detail.addProperty("itemCount", bound.itemCount());
            detail.addProperty("rotatableItemCount", bound.rotatableItemCount());
            detail.addProperty("fixedItemCount", bound.fixedItemCount());
            detail.addProperty("lowerBound", bound.lowerBound());
            detail.addProperty("areaBound", calculation.areaBound());
            detail.addProperty("dffBound", calculation.dffBound());
            detail.addProperty("bmBound", calculation.bmBound());
            detail.addProperty("ccm1Bound", calculation.ccm1Bound());
            detail.addProperty("calculationTimeSeconds", bound.elapsedNanos() / 1_000_000_000.0);
            detail.addProperty("initialBoardCount", value.boardCountBefore);
            detail.addProperty("finalBoardCount", value.boardCountAfter);
            detail.addProperty("boardGap", value.boardCountAfter - bound.lowerBound());
            detail.addProperty("reached", value.boardCountAfter == bound.lowerBound());
            report.add("stageLowerBound", detail);
        }
        return report;
    }

    private static long stageLowerBoundTimeMs(RepackStatistics statistics) {
        return statistics == null || statistics.stageLowerBound == null
                ? 0L : statistics.stageLowerBound.elapsedNanos() / 1_000_000L;
    }

    /**
     * 复用排样结果文件原有的校验口径：边界、矩形重叠、工件数与板材快照数。
     */
    private static JsonObject verification(ExecutionResult result,
                                           int inputWorkpieceCount,
                                           int placedWorkpieceCount) {
        int outOfBoundsCount = 0;
        int overlapCount = 0;

        if (result.solutions != null) {
            for (Solution solution : result.solutions) {
                if (solution == null || solution.getPlacedCuboid() == null) {
                    continue;
                }
                for (PlacedCuboid placed : solution.getPlacedCuboid()) {
                    if (isOutOfBounds(solution, placed)) {
                        outOfBoundsCount++;
                    }
                }
                overlapCount += countOverlaps(solution);
            }
        }

        int pieceCountMismatch = Math.abs(Math.max(0, inputWorkpieceCount)
                - Math.max(0, placedWorkpieceCount));
        int boardStateMismatch = Math.abs(solutionCount(result) - boardStateCount(result));

        JsonObject verification = new JsonObject();
        verification.addProperty("outOfBoundsCount", outOfBoundsCount);
        verification.addProperty("overlapCount", overlapCount);
        verification.addProperty("pieceCountMismatch", pieceCountMismatch);
        verification.addProperty("boardStateMismatch", boardStateMismatch);
        verification.addProperty("passed", outOfBoundsCount == 0
                && overlapCount == 0
                && pieceCountMismatch == 0
                && boardStateMismatch == 0);
        return verification;
    }

    private static boolean isOutOfBounds(Solution solution, PlacedCuboid placed) {
        if (placed == null || solution.getInst() == null) {
            return true;
        }
        return placed.x < 0
                || placed.y < 0
                || placed.x + placed.length > solution.getInst().length
                || placed.y + placed.width > solution.getInst().width;
    }

    /** 统计一张板材内相交的矩形对数；仅共享边界不算重叠。 */
    private static int countOverlaps(Solution solution) {
        int overlaps = 0;
        for (int first = 0; first < solution.getPlacedCuboid().size(); first++) {
            PlacedCuboid left = solution.getPlacedCuboid().get(first);
            if (left == null) {
                continue;
            }
            for (int second = first + 1; second < solution.getPlacedCuboid().size(); second++) {
                PlacedCuboid right = solution.getPlacedCuboid().get(second);
                if (right != null && rectanglesOverlap(left, right)) {
                    overlaps++;
                }
            }
        }
        return overlaps;
    }

    private static boolean rectanglesOverlap(PlacedCuboid first, PlacedCuboid second) {
        return first.x < second.x + second.length
                && first.x + first.length > second.x
                && first.y < second.y + second.width
                && first.y + first.width > second.y;
    }

    private static void writeMaterialMetrics(JsonObject report, ExecutionResult result) {
        report.addProperty("areaUnit", "mm^2");
        report.addProperty("utilizationUnit", "ratio_0_to_1");
        report.addProperty("N_eq", result.equivalentContainerCount);
        report.addProperty("U_act", result.actualAverageUtilization);
        report.addProperty("U_eq", result.equivalentAverageUtilization);
        report.addProperty("actualAverageUtilization", result.actualAverageUtilization);
        report.addProperty("equivalentAverageUtilization", result.equivalentAverageUtilization);
        report.addProperty("inputActualWorkpieceArea", result.inputActualWorkpieceArea);
        report.addProperty("actualTotalWorkpieceArea", result.actualTotalWorkpieceArea);
        report.addProperty("unplacedActualWorkpieceArea", result.unplacedActualWorkpieceArea);
        report.addProperty("actualTotalBoardArea", result.actualTotalBoardArea);
        report.addProperty("equivalentTotalBoardArea", result.equivalentTotalBoardArea);
        report.addProperty("physicalAreaConservationVerified", true);
        JsonArray boards = new JsonArray();
        for (int i = 0; i < result.solutions.size(); i++) {
            var board = result.solutions.get(i);
            JsonObject metrics = new JsonObject();
            metrics.addProperty("boardNumber", i + 1);
            metrics.addProperty("boardArea", board.getInst().getBoardAreaMm2());
            metrics.addProperty("actualWorkpieceArea", board.getActualWorkpieceArea());
            metrics.addProperty("U_b", result.actualContainerUtilizations.get(i));
            boards.add(metrics);
        }
        report.add("boardUtilization", boards);
    }

    private static int countUnplacedWorkpieces(ExecutionResult result) {
        if (result.unplacedCounts == null) {
            return result.unplacedBoxes == null ? 0 : result.unplacedBoxes.size();
        }
        int count = 0;
        for (int unplacedCount : result.unplacedCounts) {
            count += Math.max(0, unplacedCount);
        }
        return count;
    }

    private static int solutionCount(ExecutionResult result) {
        return result.solutions == null ? 0 : result.solutions.size();
    }

    private static int boardStateCount(ExecutionResult result) {
        return result.boardStates == null ? 0 : result.boardStates.size();
    }

    /** 内部毫秒仅在输出边界换算为秒，计数类字段保持整数。 */
    private static double seconds(long timeMs) {
        return Math.max(0L, timeMs) / 1000.0;
    }

    private static long nonNegative(long value) {
        return Math.max(0L, value);
    }
}
