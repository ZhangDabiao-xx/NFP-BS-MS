package org.example.beamsearch.common;
import org.example.beamsearch.lb.solver.RectangleLowerBoundSolver;

import java.util.*;

public class ExecutionResult {
    public ArrayList<Box> unplacedBoxes;
    /** 每种 Box 当前剩余的数量，数组下标与对应 Instance.boxes 一致。 */
    public int[] unplacedCounts;
    public double unplacedBoxesVol;
    public Solution solution;
    public ArrayList<Solution> solutions = new ArrayList<Solution>();
    /**
     * 每张已完成板材的几何状态快照，供后续阶段继续排样使用。
     */
    public ArrayList<BoardStateSnapshot> boardStates = new ArrayList<>();
    /** 最终结果中含有优先件的板材数，即 Sp。 */
    public int priorityBoardCount;
    /** 最终结果中只用于普通件新板的板材数，即 So。 */
    public int ordinaryBoardCount;

    /** 仅纯矩形入口按完整案例计算一次；混排的阶段下界分别记录在两阶段 RepackStatistics 中。 */
    public RectangleLowerBoundSolver.Result rectangleLowerBound;

    /** 优先件新板求解阶段实际耗时，单位为毫秒。 */
    public long prioritySolveTimeMs;
    /** 优先件全局优化阶段实际耗时，单位为毫秒。 */
    public long priorityOptimizeTimeMs;
    /** 向优先件板材插入普通件阶段实际耗时，单位为毫秒。 */
    public long ordinaryInsertionTimeMs;
    /** 插入候选、快速填空、单板验证及软截止的独立监控。 */
    public InsertionStatistics insertionStatistics = new InsertionStatistics();
    /** 普通件新板求解阶段实际耗时，单位为毫秒。 */
    public long ordinarySolveTimeMs;
    /** 普通件新板全局优化阶段实际耗时，单位为毫秒。 */
    public long ordinaryOptimizeTimeMs;
    /** 优先件全局重排的轻量监控数据；未执行时记录明确原因。 */
    public RepackStatistics priorityRepackStatistics = RepackStatistics.notRun("not_recorded");
    /** 普通件新板全局重排的轻量监控数据；未执行时记录明确原因。 */
    public RepackStatistics ordinaryRepackStatistics = RepackStatistics.notRun("not_recorded");
    /** 当前独立阶段最近一次全局重排的原始监控数据，供协调器合并到最终结果。 */
    public RepackStatistics repackStatistics = RepackStatistics.notRun("not_called");
    /** 两个优化阶段的实际累计毫秒数，仅用于统计，不再是独立预算。 */
    public long totalSolveTimeMs;
    /** 两个初始排样阶段的实际累计毫秒数，受全局截止时间约束。 */
    public long initialPackingTimeMs;
    /** 下界与完整排样流程的实际墙钟毫秒数，不含 NFP 和结果写盘。 */
    public long totalPackingTimeMs;
    /** 全局排样预算、优先阶段软配额及终止状态；内部保留毫秒，输出统一换算秒。 */
    public long packingTimeLimitMs;
    public long priorityStageBudgetMs;
    /** 仅用于混排时间分配，不作为两阶段优化器的新增停止下界。 */
    public StageLowerBound priorityAllocationLowerBound;
    public StageLowerBound totalAllocationLowerBound;
    public long allocationLowerBoundTimeMs;
    public boolean timedOut;
    public String timeoutStage = "";
    public boolean complete = true;
    /** NFP 独立阶段耗时，不扣减全局排样预算。 */
    public long nfpTimeMs;
    /** 原有基于近似矩形面积计算的平均利用率，单位为百分比。 */
    public double avgUtilization;
    /** 每张最终使用容器的真实工件面积利用率 U，按 solutions 顺序保存，取值为 [0, 1]。 */
    public ArrayList<Double> actualContainerUtilizations = new ArrayList<>();
    /** 最终排样中全部真实多边形工件的面积和。 */
    public double actualTotalWorkpieceArea;
    /** 等效容器数量 N = Nb - 1 + min(U)，其中 Nb 为实际使用容器数。 */
    public double equivalentContainerCount;
    /** Actual material utilization over the full area of the used boards. */
    public double actualAverageUtilization;
    public double equivalentAverageUtilization;
    public double actualTotalBoardArea;
    public double equivalentTotalBoardArea;
    public double inputActualWorkpieceArea;
    public double unplacedActualWorkpieceArea;


    public void setAvgUtilization() {
        double totalWorkArea = 0;
        double totalBoardArea = 0;
        for (Solution s : solutions) {
            totalWorkArea += s.getBoxesVolume();
            totalBoardArea += s.getContainerArea();
        }
        this.avgUtilization = totalBoardArea == 0
                ? 0
                : 100 * (totalWorkArea / totalBoardArea);
    }

    /** Reports the two material utilization ratios for the current (possibly partial) layout. */
    public void setActualUtilizationMetrics() {
        setActualUtilizationMetrics(true);
    }

    public void setActualUtilizationMetrics(boolean mixedPacking) {
        actualContainerUtilizations.clear();
        actualTotalWorkpieceArea = 0.0;
        actualTotalBoardArea = 0.0;
        double minimumUtilization = Double.POSITIVE_INFINITY;
        double boardArea = 0.0;

        for (Solution solution : solutions) {
            double pieceArea = solution.getActualWorkpieceArea();
            double containerArea = mixedPacking
                    ? solution.getInst().getBoardAreaMm2() : solution.getContainerArea() / 100.0;
            if (boardArea == 0.0) {
                boardArea = containerArea;
            }
            actualTotalWorkpieceArea += pieceArea;
            actualTotalBoardArea += containerArea;
            double utilization = containerArea > 0.0 ? pieceArea / containerArea : 0.0;
            actualContainerUtilizations.add(utilization);
            minimumUtilization = Math.min(minimumUtilization, utilization);
        }

        equivalentContainerCount = solutions.isEmpty() ? 0.0 : solutions.size() - 1.0 + minimumUtilization;
        equivalentTotalBoardArea = equivalentContainerCount * boardArea;
        actualAverageUtilization = actualTotalBoardArea > 0.0
                ? actualTotalWorkpieceArea / actualTotalBoardArea : 0.0;
        equivalentAverageUtilization = equivalentTotalBoardArea > 0.0
                ? actualTotalWorkpieceArea / equivalentTotalBoardArea : 0.0;
    }
}
