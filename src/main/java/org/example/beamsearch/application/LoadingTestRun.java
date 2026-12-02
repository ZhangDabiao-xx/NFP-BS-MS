package org.example.beamsearch.application;

import org.example.beamsearch.common.*;
import org.example.beamsearch.lb.entity.Item;
import org.example.beamsearch.lb.solver.RectangleLowerBoundSolver;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.nio.file.Path;
import java.nio.file.Paths;

public class LoadingTestRun {

    /**
     * 读取桥接层生成的板材与工件文件，执行优先级排样并写出排样结果文件。
     *
     * @param materialInPath 板材 CSV 文件路径，包含板材长度、宽度和颜色组
     * @param workPieceInPath 工件文件路径，包含矩形化后的 NFP 组块
     * @param outPath 单案例排样结果目录，用于写入 CSV、统计和运行日志
     * @return 案例名称、工件数、实际/等效容器数、真实平均利用率、Sp、So 和耗时组成的摘要；没有可排样工件时返回 {@code null}
     * @throws IOException 当输入文件无法读取或结果文件无法写入时抛出
     */
    public static String[] runWithImprove(String materialInPath, String workPieceInPath, String outPath) throws IOException {
        return runPacking(materialInPath, workPieceInPath, outPath);
    }

    /** 混合入口传入已测得的 NFP 时间；纯矩形及旧调用默认记为零。 */
    public static String[] runWithImprove(String materialInPath, String workPieceInPath,
                                           String outPath, long nfpTimeMs) throws IOException {
        return runPacking(materialInPath, workPieceInPath, outPath, null, nfpTimeMs);
    }

    /**
     * 保留 CLASSData 矩形入口的兼容方法。
     *
     * <p>矩形和混合案例共用同一个受限初始排样流程，避免入口之间的策略分叉。</p>
     */
    public static String[] runRectangleWithImprove(String materialInPath,
                                                   String workPieceInPath,
                                                   String outPath) throws IOException {
        return runWithImprove(materialInPath, workPieceInPath, outPath);
    }

    /** 纯矩形入口显式传入统一旋转条件；其他入口不会进入案例下界计算。 */
    public static String[] runRectangleWithImprove(String materialInPath,
                                                   String workPieceInPath,
                                                   String outPath,
                                                   boolean allowRotation) throws IOException {
        return runPacking(materialInPath, workPieceInPath, outPath, allowRotation);
    }

    private static String[] runPacking(String materialInPath,
                                       String workPieceInPath,
                                       String outPath) throws IOException {
        return runPacking(materialInPath, workPieceInPath, outPath, null);
    }

    private static String[] runPacking(String materialInPath,
                                       String workPieceInPath,
                                       String outPath,
                                       Boolean rectangleRotation) throws IOException {
        return runPacking(materialInPath, workPieceInPath, outPath, rectangleRotation, 0L);
    }

    /** 输入读取后启动完整排样时钟；下界、所有搜索阶段均共用该时钟。 */
    private static String[] runPacking(String materialInPath, String workPieceInPath, String outPath,
                                       Boolean rectangleRotation, long nfpTimeMs) throws IOException {
        long startTime = System.currentTimeMillis();
        long totalSolveTimeMs = PackingRuntimeConfig.totalSolveTimeMs();

        ProblemLoader problemLoader = new ProblemLoader(workPieceInPath);
        problemLoader.loadContainer(materialInPath);
        boolean mixedPacking = rectangleRotation == null;
        ArrayList<Instance> instances = problemLoader.LoadInstancesFromCsv(true, outPath, mixedPacking);
        if (instances.size() == 0) {
            if (rectangleRotation != null) {
                throw new IOException("纯矩形案例没有完整的可排样工件，不能计算案例下界。");
            }
            System.err.println("没有可排样工件: " + workPieceInPath);
            return null;
        }
        PrintStream oldout = System.out;
        Path oPath = Paths.get(outPath);
        String logPath = oPath.resolve("optimized.log").toString().replace("\\", "/");
        PrintStream out = new PrintStream(new FileOutputStream(logPath), true, "UTF-8");
        System.setOut(out);
        try {
            return writePackingResult(
                    instances,
                    totalSolveTimeMs,
                    oPath,
                    workPieceInPath,
                    startTime,
                    oldout,
                    rectangleRotation,
                    nfpTimeMs);
        } finally {
            // 分档实验会在同一 JVM 连续排样。正常/异常退出都关闭日志，避免 Windows 文件锁泄漏；
            // 此处只管理输出资源，不修改 baseline 的排序、预算或求解算法。
            System.setOut(oldout);
            out.close();
        }
    }

    /** 保留原求解及结果写出顺序，日志生命周期由外层统一管理。 */
    private static String[] writePackingResult(ArrayList<Instance> instances, long totalSolveTimeMs,
                                               Path oPath, String workPieceInPath, long startTime,
                                               PrintStream oldout, Boolean rectangleRotation, long nfpTimeMs) throws IOException {
        int numOfWorkpiece = 0;
        for (Instance instance : instances) {
            numOfWorkpiece = numOfWorkpiece + instance.totalBoxCount;
        }
        System.out.println("total number of nestable workpieces：" + numOfWorkpiece);

        System.out.println("Start priority-first combined packing with a shared global deadline.");
        ExecutionResult exeResult;
        // 纯矩形下界也占用同一预算，不能在截止时间外免费计算。
        try (PackingDeadline ignored = PackingDeadline.openIfAbsent(totalSolveTimeMs)) {
            RectangleLowerBoundSolver.Result caseLowerBound = rectangleRotation == null ? null
                    : calculateRectangleLowerBound(instances, workPieceInPath, rectangleRotation);
            exeResult = caseLowerBound == null
                    ? PriorityFirstPacker.solveWithTotalTime(instances, totalSolveTimeMs)
                    : PriorityFirstPacker.solveRectangleWithTotalTime(instances, totalSolveTimeMs, caseLowerBound);
        }
        exeResult.nfpTimeMs = Math.max(0L, nfpTimeMs);
        // 保留原近似矩形利用率，同时额外计算真实多边形面积口径的 U、N、Uagv。
        exeResult.setAvgUtilization();
        boolean mixedPacking = rectangleRotation == null;
        exeResult.setActualUtilizationMetrics(mixedPacking);
        if (mixedPacking) {
            verifyPhysicalAreas(instances, exeResult, numOfWorkpiece);
        }

        int containerCount = exeResult.solutions.size();
        PrintWriter pw;

        String optimizedPath = oPath.resolve("optimized.csv").toString().replace("\\", "/");
        pw = new PrintWriter(new BufferedWriter(new OutputStreamWriter(new FileOutputStream(optimizedPath), StandardCharsets.UTF_8)));
        pw.println("BatchNo, BoardNo, Color, UPI, X, Y, R, L, W, "
                + (mixedPacking ? "ActualArea_mm2" : "Area") + ", Type, SubCode");

        PrintWriter pwStatistics;
        String statisticsPath = oPath.resolve("statistics.csv").toString().replace("\\", "/");
        pwStatistics = new PrintWriter(new BufferedWriter(new OutputStreamWriter(new FileOutputStream(statisticsPath), StandardCharsets.UTF_8)));
        pwStatistics.println(mixedPacking
                ? "BatchNo,BoardNo,Color,Specification_mm,BoardArea_mm2,WorkPiecesQty,WorkPiecesArea_mm2,"
                        + "U_b_percent,OddArea_mm2,PriorityQty,OrdinaryQty,PriorityArea_mm2,OrdinaryArea_mm2"
                : "BatchNo, BoardNo, Color, Specification, BoardArea, WorkPiecesQty, WorkPiecesArea, Ratio, OddArea, PriorityQty, OrdinaryQty, PriorityArea, OrdinaryArea");

        File dir = oPath.resolve("orderId").toFile();
        if (dir.exists()) {
            File[] files = dir.listFiles();
            for (File file : files) {
                file.delete();
            }
        }
        dir.mkdir();

        int workpieceNum = 0;
        for (int j = 0; j < containerCount; j++) {
            workpieceNum += exeResult.solutions.get(j).getPlacedCuboid().size();
            List<double[]> rectList = new ArrayList<>();
            for (PlacedCuboid p : exeResult.solutions.get(j).getPlacedCuboid()) {
                int orient = 90;
                double rawL = p.box.length;
                double rawW = p.box.width;
                if (p.length == p.box.size[0] && p.width == p.box.size[1]) {
                    orient = 0;
                }

                String id;
                if (mixedPacking) {
                    PhysicalWorkpiece piece = p.physicalWorkpiece;
                    id = piece.id();
                    rawL = piece.lengthMm();
                    rawW = piece.widthMm();
                    if (piece.swapped()) {
                        orient = orient == 0 ? 90 : 0;
                    }
                } else if ((id = p.box.ids.get(0).poll()) == null) {
                    id = p.box.ids.get(1).poll();
                    if (orient == 0) {
                        orient = 90;
                    } else {
                        orient = 0;
                    }
                    rawL = p.box.width;
                    rawW = p.box.length;
                }

                if (p.x < 0 || p.y < 0 || p.x + p.length > exeResult.solutions.get(j).getInst().length
                        || p.y + p.width > exeResult.solutions.get(j).getInst().width) {
                    System.out.println("The nested workpieces in the " + j + "th large board do not meet the trimming requirements of the sheet!!!");
                }

                // p.x/p.y/p.length/p.width 都是 BeamSearch 内部的 ×10 整数单位。
                // 重叠检查必须使用同一单位，不能把毫米单位的 rawL/rawW
                // 直接与内部坐标相加。
                rectList.add(new double[]{p.x, p.y, p.x + p.length, p.y + p.width});

                pw.println(p.box.name + "," + (j + 1) + "," + p.box.color + "," + id + ","
                        + p.x + "," + p.y + "," + orient + "," + rawL
                        + "," + rawW + "," + (mixedPacking ? p.getActualWorkpieceArea() : p.box.volume) + ",0,0");
                pw.flush();
            }


            Solution board = exeResult.solutions.get(j);
            try (FileWriter fw = new FileWriter(new File(dir, "container" + (j + 1) + ".txt"))) {
                if (mixedPacking) {
                    PrintWriter boardWriter = new PrintWriter(fw);
                    writePhysicalBoard(boardWriter, board, j + 1);
                    boardWriter.println("Placement coordinates (0.1 mm): x y length width");
                    for (PlacedCuboid piece : board.getPlacedCuboid()) {
                        boardWriter.println(piece.x + " " + piece.y + " " + piece.length + " " + piece.width);
                    }
                    boardWriter.flush();
                } else {
                    fw.write(board.toString());
                    fw.write("Actual workpiece utilization U: "
                            + formatPercent(exeResult.actualContainerUtilizations.get(j)) + "%\n");
                }
            }

            for (int k = 0; k < rectList.size(); k++) {
                double[] rect1 = rectList.get(k);
                for (int l = k + 1; l < rectList.size(); l++) {
                    double[] rect2 = rectList.get(l);
                    if (rect1[0] >= rect2[2]) {
                        continue;
                    } else if (rect1[1] >= rect2[3]) {
                        continue;
                    } else if (rect1[2] <= rect2[0]) {
                        continue;
                    } else if (rect1[3] <= rect2[1]) {
                        continue;
                    }
                    System.out.println("Violation of non-overlapping constraints!!!");
                }
            }

            writeStatistics(pwStatistics, board, j + 1, mixedPacking);
            pwStatistics.flush();
        }

        String pwtotalPath = oPath.resolve("total.txt").toString().replace("\\", "/");
        PrintWriter pwTotal;
        pwTotal = new PrintWriter(new BufferedWriter(new OutputStreamWriter(new FileOutputStream(pwtotalPath), StandardCharsets.UTF_8)));
        pwTotal.println(workPieceInPath);
        pwTotal.println("Total number of nestable workpieces in this batch: " + numOfWorkpiece);
        pwTotal.println("Packing status: " + (exeResult.timedOut ? "TIMEOUT" : "COMPLETED"));
        pwTotal.println("Complete feasible packing: " + exeResult.complete);
        pwTotal.println("Timeout stage: " + (exeResult.timeoutStage.isEmpty() ? "none" : exeResult.timeoutStage));
        pwTotal.println("Placed workpieces: " + workpieceNum);
        pwTotal.println("Unplaced workpieces: " + (numOfWorkpiece - workpieceNum));
        pwTotal.println("Board counts describe: " + (exeResult.complete ? "complete solution" : "partial layout only"));
        pwTotal.println("Number of sheets used in this batch: " + containerCount);
        pwTotal.println((mixedPacking ? "Equivalent container count (N_eq): " : "Equivalent container count (N): ")
                + formatDecimal(exeResult.equivalentContainerCount));
        pwTotal.println("Priority containers (Sp): " + exeResult.priorityBoardCount);
        pwTotal.println("Ordinary containers (So): " + exeResult.ordinaryBoardCount);
        pwTotal.println("S = Sp + So: " + (exeResult.priorityBoardCount + exeResult.ordinaryBoardCount));
        if (mixedPacking) {
            pwTotal.println("Input workpiece area (mm^2): " + exeResult.inputActualWorkpieceArea);
            pwTotal.println("Placed workpiece area (mm^2): " + exeResult.actualTotalWorkpieceArea);
            pwTotal.println("Unplaced workpiece area (mm^2): " + exeResult.unplacedActualWorkpieceArea);
            pwTotal.println("Actual used board area (mm^2): " + exeResult.actualTotalBoardArea);
            pwTotal.println("Equivalent used board area (mm^2): " + exeResult.equivalentTotalBoardArea);
            writeMaterialUtilization(pwTotal, exeResult);
        } else {
            pwTotal.println("Average utilization rate of this batch: " + exeResult.avgUtilization + "%");
            pwTotal.println("Actual average utilization (Uagv): "
                    + formatPercent(exeResult.equivalentAverageUtilization) + "%");
        }
        writeSolveTiming(pwTotal, exeResult);
        writeInsertionMonitoring(pwTotal, exeResult);
        writeMixedRepackMonitoring(pwTotal, "Priority", exeResult.priorityRepackStatistics);
        writeMixedRepackMonitoring(pwTotal, "Ordinary", exeResult.ordinaryRepackStatistics);
        writeStageLowerBound(pwTotal, "Priority", exeResult.priorityRepackStatistics);
        writeStageLowerBound(pwTotal, "Ordinary", exeResult.ordinaryRepackStatistics);
        if (exeResult.rectangleLowerBound != null) {
            pwTotal.println("Rectangle case lower bound: " + exeResult.rectangleLowerBound.lowerBound());
            pwTotal.println("Rectangle allow rotation: " + exeResult.rectangleLowerBound.allowRotation());
            pwTotal.println("Lower-bound calculation time: "
                    + formatSeconds(exeResult.rectangleLowerBound.elapsedNanos() / 1_000_000L) + "s");
            pwTotal.println("Board gap to lower bound: " + (exeResult.complete
                    ? Integer.toString(containerCount - exeResult.rectangleLowerBound.lowerBound()) : "NA (incomplete)"));
            pwTotal.println("Optimization stop reason: " + exeResult.priorityRepackStatistics.stopReason);
        }
        pwTotal.println("Running time: " + ((System.currentTimeMillis() - startTime) / 1000d) + "s");

        pw.close();
        pwStatistics.close();
        pwTotal.close();

        String caseName = oPath.getFileName() == null ? "unknown" : oPath.getFileName().toString();
        RunReportWriter.write(
                oPath,
                caseName,
                exeResult,
                numOfWorkpiece,
                workpieceNum,
                mixedPacking);
        writeConsoleSummary(oldout, caseName, exeResult, workpieceNum, numOfWorkpiece, containerCount,
                mixedPacking);
        String[] summary = {firstPlacedName(exeResult), numOfWorkpiece + "", containerCount + "",
                formatDecimal(exeResult.equivalentContainerCount),
                formatPercent(exeResult.equivalentAverageUtilization) + "%",
                exeResult.priorityBoardCount + "", exeResult.ordinaryBoardCount + "",
                formatSeconds(exeResult.totalPackingTimeMs) + "s",
                exeResult.timedOut ? "TIMEOUT" : "COMPLETED", Boolean.toString(exeResult.complete)};
        if (mixedPacking) {
            summary = Arrays.copyOf(summary, summary.length + 1);
            summary[10] = formatPercent(exeResult.actualAverageUtilization) + "%";
        }
        return summary;
    }

    private static void verifyPhysicalAreas(List<Instance> instances, ExecutionResult result, int inputCount) {
        Set<PhysicalWorkpiece> unplaced = Collections.newSetFromMap(new IdentityHashMap<>());
        for (Instance instance : instances) {
            for (Box box : instance.boxes) {
                for (int index = 0; index < box.physicalPieceCount(); index++) {
                    unplaced.add(box.physicalPieceAt(index));
                }
            }
        }
        if (unplaced.size() != inputCount) {
            throw new IllegalStateException("Physical workpiece count differs from the input quantity.");
        }
        result.inputActualWorkpieceArea = unplaced.stream().mapToDouble(PhysicalWorkpiece::areaMm2).sum();
        for (Solution board : result.solutions) {
            for (PlacedCuboid placed : board.getPlacedCuboid()) {
                if (!unplaced.remove(placed.physicalWorkpiece)) {
                    throw new IllegalStateException("Unknown or duplicate physical workpiece: " + placed.box.id);
                }
            }
        }
        result.unplacedActualWorkpieceArea = unplaced.stream().mapToDouble(PhysicalWorkpiece::areaMm2).sum();
        double areaDifference = result.inputActualWorkpieceArea - result.actualTotalWorkpieceArea
                - result.unplacedActualWorkpieceArea;
        if (unplaced.size() != Arrays.stream(result.unplacedCounts).sum()
                || Math.abs(areaDifference) > Math.max(1e-6, 1e-12 * result.inputActualWorkpieceArea)) {
            throw new IllegalStateException("Physical workpiece count or area was not conserved.");
        }
    }

    private static void writeConsoleSummary(PrintStream console, String caseName, ExecutionResult result,
                                            int placed, int input, int boardCount, boolean mixedPacking) {
        String status = result.timedOut ? "TIMEOUT" : result.complete ? "COMPLETED" : "INCOMPLETE";
        console.printf(Locale.ROOT, "排样 %s | %s | 完整解=%s | 已排=%d/%d | 板数=%d | 排样时间=%ss",
                caseName, status, result.complete, placed, input, boardCount,
                formatSeconds(result.totalPackingTimeMs));
        if (mixedPacking) {
            console.printf(Locale.ROOT, " | Sp=%d | So=%d | N_eq=%s | U_act=%s%% | U_eq=%s%%",
                    result.priorityBoardCount, result.ordinaryBoardCount, formatDecimal(result.equivalentContainerCount),
                    formatPercent(result.actualAverageUtilization), formatPercent(result.equivalentAverageUtilization));
        } else {
            console.printf(Locale.ROOT, " | 利用率=%s%%", formatPercent(result.equivalentAverageUtilization));
        }
        if (result.rectangleLowerBound != null) {
            console.printf(Locale.ROOT, " | 下界=%d | 停止原因=%s",
                    result.rectangleLowerBound.lowerBound(), result.priorityRepackStatistics.stopReason);
        }
        if (result.timedOut) {
            console.print(" | 超时阶段=" + result.timeoutStage);
        }
        console.println();
        if (mixedPacking) {
            console.printf(Locale.ROOT, "阶段耗时 | 优先件初排=%ss | 优先件优化=%ss | 插入=%ss"
                            + " | 普通件初排=%ss | 普通件优化=%ss%n",
                    formatSeconds(result.prioritySolveTimeMs),
                    formatSeconds(result.priorityOptimizeTimeMs),
                    formatSeconds(result.ordinaryInsertionTimeMs),
                    formatSeconds(result.ordinarySolveTimeMs),
                    formatSeconds(result.ordinaryOptimizeTimeMs));
        }
    }

    private static void writeMaterialUtilization(PrintWriter writer, ExecutionResult result) {
        writer.println("Actual utilization U_act: " + formatPercent(result.actualAverageUtilization) + "%");
        writer.println("Equivalent utilization U_eq: " + formatPercent(result.equivalentAverageUtilization) + "%");
    }

    private static void writePhysicalBoard(PrintWriter writer, Solution board, int number) {
        writer.println("Board " + number + " | board area (mm^2): " + board.getInst().getBoardAreaMm2()
                + " | workpiece area (mm^2): " + board.getActualWorkpieceArea()
                + " | actual board utilization U_b: " + formatPercent(board.getActualBoardUtilization()) + "%");
    }

    /** 按原始案例计算一次，拒绝将被过滤或方向不一致的输入当成完整案例。 */
    private static RectangleLowerBoundSolver.Result calculateRectangleLowerBound(
            ArrayList<Instance> instances, String workPieceInPath, boolean allowRotation) throws IOException {
        if (instances.size() != 1) {
            throw new IOException("纯矩形下界入口只接受同一板材、统一优先级的单案例。");
        }
        Instance instance = instances.get(0);
        Item[] items = Item.getItems(new File(workPieceInPath));
        if (items.length == 0 || items.length != instance.totalBoxCount) {
            throw new IOException("纯矩形输入存在被过滤的工件，不能对不完整案例判定达到下界。");
        }
        for (Item item : items) {
            if (item.rotatable != allowRotation) {
                throw new IOException("工件旋转标志与 RectanglePackingApplication.ALLOW_ROTATION 不一致。");
            }
        }
        for (Box box : instance.boxes) {
            if (Item.scale(box.length) != box.size[0] || Item.scale(box.width) != box.size[1]) {
                throw new IOException("下界与排样的内部尺寸不一致。");
            }
        }
        RectangleLowerBoundSolver.Result bound = RectangleLowerBoundSolver.solveDetailed(
                instance.length, instance.width, items, allowRotation, false,
                () -> PackingDeadline.current().expired("rectangle_lower_bound"));
        System.out.printf(Locale.ROOT,
                "Rectangle case lower bound=%d, allow rotation=%s, items=%d, calculation=%.3fs.%n",
                bound.lowerBound(), allowRotation, items.length, bound.elapsedNanos() / 1_000_000_000.0);
        return bound;
    }

    /** 混排分别报告两个局部案例的下界，不与纯矩形整案例下界混为一项。 */
    private static void writeStageLowerBound(PrintWriter writer, String stage, RepackStatistics statistics) {
        if (statistics.stageLowerBound == null) {
            return;
        }
        StageLowerBound bound = statistics.stageLowerBound;
        writer.println(stage + " stage lower bound: " + bound.lowerBound());
        writer.println(stage + " stage lower-bound scope: " + bound.scope());
        writer.println(stage + " stage lower-bound items: " + bound.itemCount()
                + " (rotatable=" + bound.rotatableItemCount() + ", fixed=" + bound.fixedItemCount() + ")");
        writer.println(stage + " stage lower-bound calculation time: "
                + formatSeconds(bound.elapsedNanos() / 1_000_000L) + "s");
        writer.println(stage + " stage lower bound reached: " + (statistics.boardCountAfter == bound.lowerBound()));
    }


    /** 将混排调度监控写入结果文件。 */
    private static void writeMixedRepackMonitoring(PrintWriter writer, String stage, RepackStatistics stats) {
        if (!stats.mixedAdaptive) return;
        writer.println(stage + " optimization policy: mixed_time_sliced_vns");
        writer.println(stage + " optimization stop reason: " + stats.stopReason);
        writer.println(stage + " first large-neighborhood time: " + (stats.firstLargeNeighborhoodTimeMs < 0
                ? "NA (not attempted)" : formatSeconds(stats.firstLargeNeighborhoodTimeMs) + "s"));
        writer.println(stage + " first board-reduction time: " + (stats.firstBoardReductionTimeMs < 0
                ? "NA (not reduced)" : formatSeconds(stats.firstBoardReductionTimeMs) + "s"));
        writer.println(stage + " donor slice expirations: " + stats.donorSliceExpirations);
        writer.println(stage + " largest receiver pool: " + stats.largestReceiverPool);
        writer.println(stage + " best complete improvements: " + stats.bestCompleteImprovements);
        if (stats.priorityBatchStopping) {
            writer.println(stage + " no-gain batch duration: " + formatSeconds(stats.priorityBatchDurationMs) + "s");
            writer.println(stage + " consecutive no-gain batches: " + stats.priorityNoGainBatches);
            writer.println(stage + " distinct donor boards explored: " + stats.priorityDistinctDonors);
        }
    }

    /** 插入专属统计不参与决策；所有时间沿用秒输出。 */
    private static void writeInsertionMonitoring(PrintWriter writer, ExecutionResult result) {
        var stats = result.insertionStatistics;
        if (!stats.executed) return;
        writer.println("Insertion stop reason: " + stats.stopReason);
        writer.println("Insertion candidate pools built: " + stats.candidatePoolBuilds);
        writer.println("Insertion candidate attempts: " + stats.candidateAttempts);
        writer.println("Insertion direct/repack successes: " + stats.directSuccesses + "/" + stats.repackSuccesses);
        writer.println("Insertion single-board repack attempts: " + stats.repackAttempts);
        writer.println("Insertion reserved ordinary initial time: " + formatSeconds(stats.reservedOrdinaryInitialMs) + "s");
    }

    /** 将初始排样、全局优化、插入与总排样时间写入结果文件。 */
    private static void writeSolveTiming(PrintWriter writer, ExecutionResult result) {
        writer.println("Initial packing time: " + formatSeconds(result.initialPackingTimeMs) + "s");
        writer.println("Actual optimization time: " + formatSeconds(result.totalSolveTimeMs) + "s");
        writer.println("Packing budget scope: lower bound, initial packing, insertion and optimization; NFP excluded.");
        writer.println("Global packing time limit: " + formatSeconds(result.packingTimeLimitMs) + "s");
        writer.println("Priority solve-and-optimize allocation: " + formatSeconds(result.priorityStageBudgetMs) + "s");
        if (result.priorityAllocationLowerBound != null) {
            writer.println("Priority allocation method: post-stitching rectangle lower-bound ratio");
            writer.println("Priority allocation lower bound: " + result.priorityAllocationLowerBound.lowerBound());
            writer.println("All workpieces allocation lower bound: " + result.totalAllocationLowerBound.lowerBound());
            writer.println("Allocation lower-bound calculation time: "
                    + formatSeconds(result.allocationLowerBoundTimeMs) + "s");
        }
        writer.println("NFP stitching time: " + formatSeconds(result.nfpTimeMs) + "s");
        writer.println("Priority solve time: " + formatSeconds(result.prioritySolveTimeMs) + "s");
        writer.println("Priority optimize time: " + formatSeconds(result.priorityOptimizeTimeMs) + "s");
        writer.println("Ordinary insertion time: " + formatSeconds(result.ordinaryInsertionTimeMs) + "s");
        writer.println("Ordinary solve time: " + formatSeconds(result.ordinarySolveTimeMs) + "s");
        writer.println("Ordinary optimize time: " + formatSeconds(result.ordinaryOptimizeTimeMs) + "s");
        writer.println("Total packing time (including ordinary insertion): "
                + formatSeconds(result.totalPackingTimeMs) + "s");
        writer.println("Total algorithm time (NFP + packing): "
                + formatSeconds(result.nfpTimeMs + result.totalPackingTimeMs) + "s");
        writer.flush();
    }

    private static String formatSeconds(long timeMs) {
        return String.format(Locale.ROOT, "%.3f", timeMs / 1000.0);
    }

    /**
     * 将比率形式的利用率转换为固定小数位的百分数文本，不附加百分号。
     *
     * @param utilization 取值通常为 [0, 1] 的利用率比率。
     * @return 适合写入结果文本或控制台的百分数数值。
     */
    private static String formatPercent(double utilization) {
        return String.format(Locale.ROOT, "%.4f", utilization * 100.0);
    }

    /**
     * 将统计数值格式化为固定小数位文本。
     *
     * @param value 待输出的统计数值。
     * @return 保留四位小数的文本。
     */
    private static String formatDecimal(double value) {
        return String.format(Locale.ROOT, "%.4f", value);
    }

    /**
     * 输出一张板材的统计信息。整体排样后同一张板可以同时包含两种 Color，
     * 因此不能再使用第一件工件的颜色代表整张板。
     */
    private static void writeStatistics(PrintWriter writer, Solution solution, int boardNumber,
                                        boolean mixedPacking) {
        int priorityCount = 0;
        int ordinaryCount = 0;
        double priorityArea = 0;
        double ordinaryArea = 0;

        for (PlacedCuboid placedCuboid : solution.getPlacedCuboid()) {
            if ("1".equals(placedCuboid.box.color)
                    || "true".equalsIgnoreCase(placedCuboid.box.color)) {
                priorityCount++;
                priorityArea += mixedPacking ? placedCuboid.getActualWorkpieceArea() : placedCuboid.getVolume();
            } else {
                ordinaryCount++;
                ordinaryArea += mixedPacking ? placedCuboid.getActualWorkpieceArea() : placedCuboid.getVolume();
            }
        }

        String color = priorityCount > 0 && ordinaryCount > 0
                ? "MIXED"
                : priorityCount > 0 ? "1" : "0";

        if (mixedPacking) {
            Instance instance = solution.getInst();
            double boardArea = instance.getBoardAreaMm2();
            double pieceArea = priorityArea + ordinaryArea;
            String name = solution.getPlacedCuboid().isEmpty() ? "unknown" : solution.getPlacedCuboid().get(0).box.name;
            writer.println(name + "," + boardNumber + "," + color + ","
                    + instance.getBoardLengthMm() + "*" + instance.getBoardWidthMm() + ","
                    + boardArea + "," + (priorityCount + ordinaryCount) + "," + pieceArea + ","
                    + formatPercent(solution.getActualBoardUtilization()) + "," + (boardArea - pieceArea) + ","
                    + priorityCount + "," + ordinaryCount + "," + priorityArea + "," + ordinaryArea);
            return;
        }

        writer.println(solution.getPlacedCuboid().isEmpty()
                ? "unknown," + boardNumber + "," + color + ","
                + solution.getInst().length + "*" + solution.getInst().width + ","
                + solution.getContainerArea() + ",0,0,0%,0,0,0,0,0"
                : solution.getPlacedCuboid().get(0).box.name + "," + boardNumber + "," + color + ","
                + solution.getInst().length + "*" + solution.getInst().width + ","
                + solution.getContainerArea() + "," + solution.getPlacedCuboid().size() + ","
                + solution.getBoxesVolume() + "," + solution.getUtilization() + "%,"
                + priorityCount + "," + ordinaryCount + "," + priorityArea + "," + ordinaryArea);
    }

    private static String firstPlacedName(ExecutionResult result) {
        for (Solution solution : result.solutions) {
            if (!solution.getPlacedCuboid().isEmpty()) {
                return solution.getPlacedCuboid().get(0).box.name;
            }
        }
        return "unknown";
    }

}
