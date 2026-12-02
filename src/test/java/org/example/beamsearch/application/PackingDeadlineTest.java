package org.example.beamsearch.application;

import com.google.gson.JsonParser;
import org.example.beamsearch.common.Box;
import org.example.beamsearch.common.Container;
import org.example.beamsearch.common.ExecutionResult;
import org.example.beamsearch.common.Instance;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

/** 用可控单调时钟验证截止条件，避免依赖机器速度或长时间休眠。 */
class PackingDeadlineTest {
    @TempDir
    Path temporary;

    @Test
    void allocatesFromLowerBoundsAndClampsTheShareToTheGlobalBudget() {
        assertEquals(75_000, PriorityFirstPacker.priorityStageBudgetMs(300_000, 25, 100));
        assertEquals(300_000, PriorityFirstPacker.priorityStageBudgetMs(300_000, 100, 100));
        assertEquals(0, PriorityFirstPacker.priorityStageBudgetMs(300_000, 0, 100));
        assertEquals(300_000, PriorityFirstPacker.priorityStageBudgetMs(300_000, 101, 100));
        assertEquals(0, PriorityFirstPacker.priorityStageBudgetMs(300_000, 1, 0));
    }

    @Test
    void exactDeadlinePreservesFirstTimeoutStageAndScopeDoesNotLeak() {
        AtomicLong nanos = new AtomicLong();
        try (PackingDeadline budget = PackingDeadline.open(1000, nanos::get)) {
            nanos.set(999_000_000L);
            assertFalse(budget.expired("priority_initial"));
            nanos.set(1_000_000_000L);
            assertTrue(budget.expired("ordinary_insertion"));
            assertTrue(budget.expired("ordinary_initial"));
            assertEquals("ordinary_insertion", budget.timeoutStage());
        }
        assertNull(PackingDeadline.current());
    }

    @Test
    void everyStageStopsAtTheSharedDeadlineAndRetainsItsExistingPlacements() {
        for (String stage : List.of("priority_initial", "priority_optimization", "ordinary_insertion",
                "ordinary_initial", "ordinary_optimization")) {
            AtomicLong nanos = new AtomicLong();
            PrintStream original = System.out;
            try (PrintStream capture = new PrintStream(new ByteArrayOutputStream()) {
                @Override
                public void println(String line) {
                    if (line.equals("Stage: " + stage)) {
                        nanos.set(1_000_000_000L);
                    }
                    super.println(line);
                }
            }; PackingDeadline ignored = PackingDeadline.open(1000, nanos::get)) {
                System.setOut(capture);
                ExecutionResult result = PriorityFirstPacker.solveWithTotalTime(mixed(), 1000);
                assertTrue(result.timedOut, stage);
                assertEquals(stage, result.timeoutStage);
                int placed = result.solutions.stream().mapToInt(s -> s.getPlacedCuboid().size()).sum();
                assertEquals(4, placed + Arrays.stream(result.unplacedCounts).sum(), stage);
                assertEquals(result.solutions.size(), result.boardStates.size(), stage);
                assertEquals(stage.equals("ordinary_optimization"), result.complete, stage);
                if (stage.equals("ordinary_optimization")) {
                    assertEquals(4, placed, "A full incumbent remains available when only optimization times out.");
                }
                assertEquals(1000, result.totalPackingTimeMs);
            } finally {
                System.setOut(original);
            }
        }
    }

    @Test
    void priorityOptimizationSubtractsInitialTimeAndDoesNotBorrowFromOrdinaryTime() {
        AtomicLong nanos = new AtomicLong();
        PrintStream original = System.out;
        try (PrintStream capture = new PrintStream(new ByteArrayOutputStream()) {
            @Override
            public void println(String line) {
                // 本例优先下界2、总下界4：500ms 配额减去400ms初排，只能申请100ms优化。
                if (line.startsWith("Utilization of the 1th large board:")) {
                    nanos.set(400_000_000L);
                }
            }
        }; PackingDeadline ignored = PackingDeadline.open(1000, nanos::get)) {
            System.setOut(capture);
            ExecutionResult result = PriorityFirstPacker.solveWithTotalTime(mixed(), 1000);
            assertEquals(500, result.priorityStageBudgetMs);
            assertEquals(400, result.prioritySolveTimeMs);
            assertEquals(100, result.priorityRepackStatistics.requestedTimeLimitMs);
            assertTrue(result.complete);
            assertFalse(result.timedOut);
        } finally {
            System.setOut(original);
        }
    }

    @Test
    void initialPackingMayExceedItsSoftShareButThenPriorityOptimizationReceivesZero() {
        AtomicLong nanos = new AtomicLong();
        PrintStream original = System.out;
        try (PrintStream capture = new PrintStream(new ByteArrayOutputStream()) {
            @Override
            public void println(String line) {
                if (line.startsWith("Utilization of the 1th large board:")) {
                    nanos.set(800_000_000L);
                }
            }
        }; PackingDeadline ignored = PackingDeadline.open(1000, nanos::get)) {
            System.setOut(capture);
            ExecutionResult result = PriorityFirstPacker.solveWithTotalTime(mixed(), 1000);
            assertEquals(500, result.priorityStageBudgetMs);
            assertEquals(800, result.prioritySolveTimeMs);
            assertEquals(0, result.priorityRepackStatistics.requestedTimeLimitMs);
            assertFalse(result.priorityRepackStatistics.executed);
            assertTrue(result.complete);
            assertFalse(result.timedOut);
        } finally {
            System.setOut(original);
        }
    }

    @Test
    void firstBeamWidthAlsoStopsInsideItsSearchAndPreservesRemainingCounts() {
        AtomicLong nanos = new AtomicLong();
        Instance instance = instance("1", "many", 50, 60, 60);
        try (PackingDeadline budget = PackingDeadline.open(30, () -> nanos.getAndAdd(1_000_000L))) {
            var spaces = new org.example.beamsearch.spacemanager.SpaceManager(
                    org.example.beamsearch.common.SpaceComparator.getSpaceComparator(instance, 1));
            var search = new org.example.beamsearch.algo.BeamSearch(spaces, instance);
            ExecutionResult result = search.solveUntil(budget.deadlineMillis(), 18, 128, 1000);
            int placed = result.solutions.stream().mapToInt(s -> s.getPlacedCuboid().size()).sum();
            assertEquals(50, placed + Arrays.stream(result.unplacedCounts).sum());
            assertTrue(Arrays.stream(result.unplacedCounts).sum() > 0);
            assertTrue(budget.elapsedMs() < 100, "First-width search must not ignore its deadline.");
        }
    }

    @Test
    void localBoardSearchExpiryContinuesPackingWithoutDeclaringGlobalTimeout() {
        AtomicLong nanos = new AtomicLong();
        Instance instance = instance("1", "many", 6, 60, 60);
        // 人工推进时钟使单板搜索中途到时，验证仍会继续后续板材，且没有丢失数量。
        try (PackingDeadline budget = PackingDeadline.open(3000, () -> nanos.getAndAdd(1_000_000L))) {
            var spaces = new org.example.beamsearch.spacemanager.SpaceManager(
                    org.example.beamsearch.common.SpaceComparator.getSpaceComparator(instance, 1));
            var search = new org.example.beamsearch.algo.BeamSearch(spaces, instance);
            ExecutionResult result = search.solveUntil(budget.deadlineMillis(), 2, 128, 20);
            assertEquals(6, result.solutions.size());
            assertEquals(6, result.solutions.stream().mapToInt(s -> s.getPlacedCuboid().size()).sum());
            assertEquals(0, Arrays.stream(result.unplacedCounts).sum());
            assertFalse(budget.expired("priority_initial"));
        }
    }

    @Test
    void expiredBeforeSearchReportsAllItemsUnplacedAndSecondsOnly() throws Exception {
        AtomicLong nanos = new AtomicLong();
        ExecutionResult result;
        try (PackingDeadline ignored = PackingDeadline.open(0, nanos::get)) {
            result = PriorityFirstPacker.solveWithTotalTime(mixed(), 0);
        }
        assertTrue(result.timedOut);
        assertFalse(result.complete);
        assertEquals(4, Arrays.stream(result.unplacedCounts).sum());
        result.nfpTimeMs = 1250;
        Path reportPath = RunReportWriter.write(temporary, "timeout", result, 4, 0);
        var report = JsonParser.parseString(Files.readString(reportPath)).getAsJsonObject();
        assertEquals("TIMEOUT", report.get("status").getAsString());
        assertEquals("partial_layout", report.get("boardCountScope").getAsString());
        assertFalse(report.getAsJsonObject("verification").get("passed").getAsBoolean());
        assertFalse(report.has("timingMs"));
        assertEquals(1.25, report.getAsJsonObject("timingSeconds").get("nfpStitching").getAsDouble());
        assertFalse(Files.readString(reportPath).contains("TimeMs\""));
    }

    @Test
    void timeoutRunnerStillWritesTotalAndReportsNfpAndAllFiveStagesInSeconds() throws Exception {
        Path material = temporary.resolve("material.csv");
        Path pieces = temporary.resolve("workpiece.csv");
        Path output = temporary.resolve("output");
        Files.createDirectories(output);
        Files.writeString(material, "Color,Length,Width,Grain\n1,100,100,0\n");
        Files.writeString(pieces, "BatchNo,UPI,Qty,Color,Length,Width,IsSpecial,Rotatable\n"
                + "case,piece,2,1,60,60,0,1\n");
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        PrintStream original = System.out;
        try (PrintStream capture = new PrintStream(bytes, true, java.nio.charset.StandardCharsets.UTF_8);
             PackingDeadline ignored = PackingDeadline.open(0, () -> 0L)) {
            System.setOut(capture);
            LoadingTestRun.runWithImprove(material.toString(), pieces.toString(), output.toString(), 1250);
        } finally {
            System.setOut(original);
        }
        String total = Files.readString(output.resolve("total.txt"));
        List<String> console = bytes.toString(java.nio.charset.StandardCharsets.UTF_8).lines().toList();
        assertEquals(2, console.size());
        assertTrue(console.get(0).contains("TIMEOUT"));
        assertTrue(console.get(0).contains("0/2"));
        assertTrue(console.get(0).contains("U_act="));
        assertTrue(console.get(0).contains("U_eq="));
        assertEquals("阶段耗时 | 优先件初排=0.000s | 优先件优化=0.000s | 插入=0.000s"
                + " | 普通件初排=0.000s | 普通件优化=0.000s", console.get(1));
        assertTrue(total.contains("Packing status: TIMEOUT"));
        assertTrue(total.contains("Complete feasible packing: false"));
        assertTrue(total.contains("Unplaced workpieces: 2"));
        for (String line : List.of("NFP stitching time: 1.250s", "Priority solve time: 0.000s",
                "Priority optimize time: 0.000s", "Ordinary insertion time: 0.000s",
                "Ordinary solve time: 0.000s", "Ordinary optimize time: 0.000s",
                "Global packing time limit: 0.000s")) {
            assertTrue(total.contains(line), line);
        }
        assertEquals(1, Files.readAllLines(output.resolve("optimized.csv")).size());
    }

    @Test
    void ordinaryOnlyAndPriorityOnlyRemainCompleteWithoutConsumingArtificialTime() {
        for (String color : List.of("0", "1")) {
            AtomicLong nanos = new AtomicLong();
            try (PackingDeadline ignored = PackingDeadline.open(1000, nanos::get)) {
                ExecutionResult result = PriorityFirstPacker.solveWithTotalTime(
                        List.of(instance(color, "single", 2, 60, 60)), 1000);
                assertTrue(result.complete);
                assertFalse(result.timedOut);
                assertEquals(2, result.solutions.size());
                assertEquals(color.equals("1") ? 2 : 0, result.priorityBoardCount);
            }
        }
    }

    private static List<Instance> mixed() {
        // 普通件面积与优先件之和超过板面积，插入必失败，确保能覆盖普通件阶段。
        return List.of(instance("1", "priority", 2, 60, 60), instance("0", "ordinary", 2, 90, 90));
    }

    @Test
    void ordinaryInitialReservationIsCappedByRemainingTimeAndDoesNotChangeTheGlobalLimit() {
        assertEquals(20_000, PriorityFirstPacker.ordinaryInitialReserveMs(100_000, 10));
        assertEquals(500, PriorityFirstPacker.ordinaryInitialReserveMs(500, 10));
        assertEquals(0, PriorityFirstPacker.ordinaryInitialReserveMs(1000, 0));
        assertEquals(1_000, PackingRuntimeConfig.initialBoardTimeMs());
    }

    private static Instance instance(String color, String id, int count, int length, int width) {
        Container container = new Container(color, 100, 100, 0);
        HashMap<String, Container> containers = new HashMap<>();
        containers.put(color, container);
        Box box = new Box();
        box.initializeWitColorFromCsv(Arrays.asList("case", id, Integer.toString(count), color,
                Integer.toString(length), Integer.toString(width), "0", "1"), containers, 1);
        return new Instance(new ArrayList<>(List.of(box)), container);
    }
}
