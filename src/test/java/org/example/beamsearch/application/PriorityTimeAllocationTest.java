package org.example.beamsearch.application;

import com.google.gson.JsonParser;
import org.example.beamsearch.common.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import static org.example.beamsearch.application.StageLowerBoundCalculatorTest.*;
import static org.junit.jupiter.api.Assertions.*;

/** 使用面积差异明显的物品验证真实协调器，避免只验证比例公式本身。 */
class PriorityTimeAllocationTest {
    @TempDir Path temporary;

    @Test
    void largePriorityItemsReceiveBoardWorkloadShareRatherThanTheirQuantityShare() throws Exception {
        Box priority = box("large", 2, 9, 9, false);
        Box ordinary = box("small", 8, 1, 1, false);
        ordinary.color = "0";
        try (PackingDeadline ignored = PackingDeadline.open(1000, () -> 0L)) {
            ExecutionResult result = PriorityFirstPacker.solveWithTotalTime(List.of(instance(priority, ordinary)), 1000);
            assertTrue(result.complete);
            assertEquals(2, result.priorityAllocationLowerBound.lowerBound());
            assertEquals(2, result.totalAllocationLowerBound.lowerBound());
            assertEquals(1000, result.priorityStageBudgetMs); // 数量占比只有2/10。
            assertNull(result.priorityRepackStatistics.stageLowerBound);
            Path reportFile = RunReportWriter.write(temporary, "allocation", result, 10, 10);
            var report = JsonParser.parseString(Files.readString(reportFile)).getAsJsonObject();
            var allocation = report.getAsJsonObject("priorityTimeAllocation");
            assertEquals(1.0, allocation.get("ratio").getAsDouble());
            assertEquals(1.0, allocation.get("priorityStageBudgetSeconds").getAsDouble());
            assertFalse(Files.readString(reportFile).contains("elapsedNanos"));
        }
    }

    @Test
    void lowerBoundPrecalculationCannotContinuePackingPastTheGlobalDeadline() {
        AtomicLong nanos = new AtomicLong();
        PrintStream original = System.out;
        Box ordinary = box("ordinary", 2, 9, 9, false);
        ordinary.color = "0";
        try (PrintStream capture = new PrintStream(new ByteArrayOutputStream()) {
            @Override public void println(String line) {
                if (line.startsWith("[Stage lower bound]")) nanos.set(1_000_000_000L);
                super.println(line);
            }
        }; PackingDeadline ignored = PackingDeadline.open(1000, nanos::get)) {
            System.setOut(capture);
            ExecutionResult result = PriorityFirstPacker.solveWithTotalTime(
                    List.of(instance(box("priority", 2, 6, 6, false), ordinary)), 1000);
            assertTrue(result.timedOut);
            assertEquals("time_allocation_lower_bounds", result.timeoutStage);
            assertFalse(result.complete);
            assertEquals(4, java.util.Arrays.stream(result.unplacedCounts).sum());
            assertEquals(1000, result.allocationLowerBoundTimeMs);
        } finally {
            System.setOut(original);
        }
    }

    @Test
    void lowerBoundAndInitialTimeAreBothDeductedFromThePriorityQuota() {
        AtomicLong nanos = new AtomicLong();
        PrintStream original = System.out;
        Box ordinary = box("ordinary", 2, 9, 9, false);
        ordinary.color = "0";
        try (PrintStream capture = new PrintStream(new ByteArrayOutputStream()) {
            @Override public void println(String line) {
                if (line.startsWith("[Stage lower bound]")) nanos.set(200_000_000L);
                if (line.startsWith("Utilization of the 1th large board:")) nanos.set(400_000_000L);
                super.println(line);
            }
        }; PackingDeadline ignored = PackingDeadline.open(1000, nanos::get)) {
            System.setOut(capture);
            ExecutionResult result = PriorityFirstPacker.solveWithTotalTime(
                    List.of(instance(box("priority", 2, 6, 6, false), ordinary)), 1000);
            assertTrue(result.complete);
            assertEquals(500, result.priorityStageBudgetMs);
            assertEquals(200, result.allocationLowerBoundTimeMs);
            assertEquals(200, result.prioritySolveTimeMs);
            assertEquals(100, result.priorityRepackStatistics.requestedTimeLimitMs);
        } finally {
            System.setOut(original);
        }
    }

    @Test
    void cancelledBoundRetainsAreaBoundAndPerItemOrientationPolicy() {
        var bound = StageLowerBoundCalculator.calculate(instance(box("fixed", 4, 6, 4, false)),
                "allocation_all_rectangles", () -> true);
        assertEquals(1, bound.lowerBound());
        assertEquals(0, bound.calculation().dffBound());
        assertNull(bound.calculation().bmBound());
        assertEquals(0, bound.rotatableItemCount());
    }
}
