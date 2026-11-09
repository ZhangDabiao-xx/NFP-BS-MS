package org.example.beamsearch.algo;

import org.example.beamsearch.common.*;
import org.example.beamsearch.spacemanager.SpaceManager;
import org.junit.jupiter.api.Test;

import java.util.*;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

/** 注入局部解和时钟，验证早扩张、限时轮换、事务提交及最好完整解，而非依赖机器速度。 */
class MixedRepackSearchTest {
    @Test
    void priorityOnlyStopCanExitBeforeOneSweepWhileOrdinaryKeepsItsExistingPolicy() {
        Instance instance = instance(200);
        int[] counts = new int[50];
        Arrays.fill(counts, 4);
        Harness priority = new Harness(instance, Mode.STALL);
        ExecutionResult result = new MixedRepackSearch(priority.search, instance, new Random(1), null,
                priority.stats, priority.clock::get, true).solve(seed(instance, counts), 10000);
        assertEquals("priority_no_gain_batches", priority.stats.stopReason);
        assertEquals(0, priority.stats.noImprovementSweeps);
        assertTrue(priority.stats.priorityNoGainBatches >= 3);
        assertTrue(priority.stats.priorityDistinctDonors >= 3);
        assertTrue(priority.stats.tripleRepackAttempts > 0);
        assertComplete(result, 200);
        Harness ordinary = new Harness(instance, Mode.STALL);
        ordinary.run(seed(instance, counts));
        assertFalse(ordinary.stats.priorityBatchStopping);
        assertTrue(priority.clock.get() < ordinary.clock.get());
    }

    @Test
    void probesLargeNeighborhoodBeforeCompletingOneSweepAndRotatesDonors() {
        Instance instance = instance(200);
        int[] counts = new int[50];
        Arrays.fill(counts, 4);
        Harness h = new Harness(instance, Mode.STALL);
        ExecutionResult result = h.run(seed(instance, counts));
        assertEquals(0, h.search.firstTripleSweep);
        assertTrue(h.stats.firstLargeNeighborhoodTimeMs <= 2000);
        assertTrue(h.stats.tripleRepackAttempts > 0);
        assertTrue(h.stats.donorSliceExpirations > 0);
        assertTrue(h.stats.candidateBoardAttempts > 1);
        assertTrue(h.stats.largestReceiverPool <= 12);
        assertTrue(h.stats.pairCandidatesGenerated <= 78 * h.stats.candidateBoardAttempts);
        assertTrue(h.stats.tripleCandidatesGenerated <= 24 * h.stats.candidateBoardAttempts);
        assertComplete(result, 200);
    }

    @Test
    void fourBoardsCanUseThreeReceiversAndContinueSmallSearchAfterReduction() {
        Instance instance = instance(4);
        Harness h = new Harness(instance, Mode.TRIPLE_REDUCE);
        ExecutionResult result = h.run(seed(instance, 1, 1, 1, 1));
        assertEquals(3, result.solutions.size());
        assertEquals(1, h.stats.boardReductions);
        assertEquals(1, h.stats.tripleBoardReductions);
        assertTrue(h.stats.firstBoardReductionTimeMs >= 0);
        assertTrue(h.search.smallAfterReduction);
        assertComplete(result, 4);
    }

    @Test
    void rejectsInvalidResidualDonorWithoutChangingAnyCommittedBoard() {
        Instance instance = instance(6);
        ExecutionResult original = seed(instance, 2, 2, 2);
        List<Solution> boards = List.copyOf(original.solutions);
        Harness h = new Harness(instance, Mode.INVALID_DONOR);
        ExecutionResult result = h.run(original);
        assertEquals(1, h.stats.rejectedPartialTransfers);
        assertEquals(0, h.stats.committedPartialTransfers);
        for (int i = 0; i < boards.size(); i++) assertSame(boards.get(i), result.solutions.get(i));
        assertComplete(result, 6);
    }

    @Test
    void timedOutLocalSearchDoesNotStartResidualRebuildOrLoseItems() {
        Instance instance = instance(6);
        Harness h = new Harness(instance, Mode.EXPIRE_PARTIAL);
        ExecutionResult result = h.run(seed(instance, 2, 2, 2));
        assertEquals(0, h.search.rebuildCalls);
        assertFalse(h.stats.timeLimitReached, "局部超时不等于阶段全局超时，允许停滞提前退出。");
        assertEquals("mixed_stagnation", h.stats.stopReason);
        assertTrue(h.clock.get() <= 10000);
        assertComplete(result, 6);
    }

    @Test
    void phaseDeadlineStopsAttemptsAndKeepsItsCompleteIncumbent() {
        Instance instance = instance(6);
        Harness h = new Harness(instance, Mode.EXPIRE_PARTIAL);
        ExecutionResult result = new MixedRepackSearch(h.search, instance, new Random(1), null, h.stats,
                h.clock::get).solve(seed(instance, 2, 2, 2), 100);
        assertTrue(h.stats.timeLimitReached);
        assertEquals("time_limit_reached", h.stats.stopReason);
        assertEquals(100, h.clock.get());
        assertComplete(result, 6);
    }

    @Test
    void acceptedWorkingTransfersDoNotReplaceAnEqualQualityStoredIncumbent() {
        Instance instance = instance(8);
        ExecutionResult original = seed(instance, 1, 2, 2, 3);
        List<Solution> boards = List.copyOf(original.solutions);
        Harness h = new Harness(instance, Mode.EQUAL_QUALITY_TRANSFER);
        ExecutionResult result = h.run(original);
        assertEquals(1, h.stats.committedPartialTransfers);
        assertEquals(1, h.stats.incumbentRestorations);
        for (int i = 0; i < boards.size(); i++) assertSame(boards.get(i), result.solutions.get(i));
        assertComplete(result, 8);
    }

    @Test
    void realSolverReturnsACompleteLegalIncumbentWithinItsDeadline() {
        Instance instance = instance(11);
        BeamSearch search = new BeamSearch(manager(instance), instance);
        long started = System.currentTimeMillis();
        ExecutionResult result = search.improveMixedByRepack(seed(instance, 3, 3, 3, 2), new Random(1), null, started + 500);
        assertTrue(System.currentTimeMillis() - started < 2000);
        assertTrue(result.solutions.size() <= 4);
        assertTrue(search.getLastRepackStatistics().mixedAdaptive);
        assertComplete(result, 11);
    }

    private enum Mode { STALL, TRIPLE_REDUCE, INVALID_DONOR, EXPIRE_PARTIAL, EQUAL_QUALITY_TRANSFER }

    private static final class Harness {
        final AtomicLong clock = new AtomicLong();
        final RepackStatistics stats = new RepackStatistics();
        final ScriptedSearch search;
        final Instance instance;
        Harness(Instance instance, Mode mode) {
            this.instance = instance;
            search = new ScriptedSearch(instance, mode, clock, stats);
        }
        ExecutionResult run(ExecutionResult seed) {
            return new MixedRepackSearch(search, instance, new Random(1), null, stats, clock::get).solve(seed, 10000);
        }
    }

    private static final class ScriptedSearch extends BeamSearch {
        final Mode mode;
        final AtomicLong clock;
        final RepackStatistics stats;
        boolean moved, reduced, smallAfterReduction;
        int firstTripleSweep = -1, rebuildCalls;
        ScriptedSearch(Instance instance, Mode mode, AtomicLong clock, RepackStatistics stats) {
            super(manager(instance), instance);
            this.mode = mode;
            this.clock = clock;
            this.stats = stats;
        }
        @Override ExecutionResult solveRepackCandidate(Instance local, int receivers, boolean decNode, long deadline) {
            clock.set(Math.min(deadline, clock.get() + 100));
            if (receivers == 3 && firstTripleSweep < 0) firstTripleSweep = stats.noImprovementSweeps;
            if (reduced && receivers < 3) smallAfterReduction = true;
            if (mode == Mode.TRIPLE_REDUCE && receivers == 3 && !reduced) {
                reduced = true;
                return layout(local, receivers, local.totalBoxCount);
            }
            boolean partial = mode == Mode.INVALID_DONOR || mode == Mode.EXPIRE_PARTIAL
                    || (mode == Mode.EQUAL_QUALITY_TRANSFER && stats.candidateBoardAttempts > 1);
            if (partial && (!moved || mode == Mode.EXPIRE_PARTIAL) && local.totalBoxCount - 1 <= receivers * 4) {
                moved = true;
                if (mode == Mode.EXPIRE_PARTIAL) clock.set(deadline);
                return layout(local, receivers, local.totalBoxCount - 1);
            }
            return layout(local, receivers, 0);
        }
        @Override ExecutionResult rebuildDonor(Instance local, long deadline) {
            rebuildCalls++;
            ExecutionResult result = layout(local, 1, local.totalBoxCount);
            if (mode == Mode.INVALID_DONOR) result.solutions.get(0).getPlacedCuboid().get(0).x = -1;
            return result;
        }
    }

    private static Instance instance(int count) {
        Container board = new Container("1", 10, 10, 0);
        Box box = new Box();
        HashMap<String, Container> containers = new HashMap<>();
        containers.put("1", board);
        box.initializeWitColorFromCsv(List.of("case", "square", "" + count, "1", "5", "5", "0", "1"), containers, 1);
        return new Instance(new ArrayList<>(List.of(box)), board);
    }

    private static SpaceManager manager(Instance instance) {
        return new SpaceManager(SpaceComparator.getSpaceComparator(instance, 1));
    }

    private static ExecutionResult seed(Instance instance, int... counts) {
        ExecutionResult result = new ExecutionResult();
        for (int count : counts) {
            Solution board = new Solution(instance);
            for (int i = 0; i < count; i++) board.add(piece(instance.boxes[0], i));
            result.solutions.add(board);
        }
        result.solution = result.solutions.get(result.solutions.size() - 1);
        result.setAvgUtilization();
        return result;
    }

    private static ExecutionResult layout(Instance instance, int boards, int placed) {
        ExecutionResult result = new ExecutionResult();
        result.unplacedBoxes = new ArrayList<>();
        for (int i = 0; i < boards; i++) result.solutions.add(new Solution(instance));
        int index = 0;
        for (Box box : instance.boxes) for (int i = 0; i < box.count; i++, index++) {
            if (index < placed) result.solutions.get(index % boards).add(piece(box, index / boards));
            else { result.unplacedBoxes.add(box); result.unplacedBoxesVol += box.volume; }
        }
        return result;
    }

    private static PlacedCuboid piece(Box box, int slot) {
        return new PlacedCuboid(slot % 2 * 50, slot / 2 * 50, 50, 50, box, 0);
    }

    private static void assertComplete(ExecutionResult result, int count) {
        assertEquals(count, result.solutions.stream().mapToInt(s -> s.getPlacedCuboid().size()).sum());
        for (Solution board : result.solutions) {
            Set<String> cells = new HashSet<>();
            for (PlacedCuboid piece : board.getPlacedCuboid()) {
                assertEquals(50, piece.length);
                assertEquals(50, piece.width);
                assertTrue(piece.x == 0 || piece.x == 50);
                assertTrue(piece.y == 0 || piece.y == 50);
                assertTrue(cells.add(piece.x + "," + piece.y));
            }
        }
    }
}
