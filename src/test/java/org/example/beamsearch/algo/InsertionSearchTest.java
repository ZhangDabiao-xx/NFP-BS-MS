package org.example.beamsearch.algo;

import org.example.beamsearch.blockgenerator.BlockGenerator;
import org.example.beamsearch.blockgenerator.GeneralBlock;
import org.example.beamsearch.common.*;
import org.example.beamsearch.application.PackingDeadline;
import org.example.beamsearch.spacemanager.SpaceManager;
import org.junit.jupiter.api.Test;
import java.io.BufferedReader;
import java.io.StringReader;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class InsertionSearchTest {
    private Instance instance(String... rows) throws Exception {
        Container board = new Container("mixed", 100, 100, 0);
        var containers = new HashMap<String, Container>();
        containers.put("0", board); containers.put("1", board);
        Instance loaded = new Instance();
        loaded.loadFromCsvFile(new BufferedReader(new StringReader(
                "BatchNo,UPI,Qty,Color,Length,Width,IsSpecial,Rotatable\n" + String.join("\n", rows))), containers);
        return new Instance(new ArrayList<>(Arrays.asList(loaded.boxes)), board);
    }

    private BeamSearch search(Instance instance) {
        return new BeamSearch(new SpaceManager(SpaceComparator.getSpaceComparator(instance, 1)), instance);
    }

    private BoardStateSnapshot seed(Instance instance) {
        List<PlacedCuboid> placed = List.of(new PlacedCuboid(0, 0, 600, 1000, instance.boxes[0], 0));
        return new BoardStateSnapshot(placed, SpaceManager.calculateResidualSpaces(1000, 1000, placed));
    }

    @Test void lightweightOrderMatchesTheOriginalTwoStableSorts() throws Exception {
        Random random = new Random(4);
        String[] rows = new String[120];
        for (int i = 0; i < rows.length; i++) rows[i] = "case,id" + i + ",1," + (i % 3 == 0 ? "1" : "0")
                + "," + (10 + random.nextInt(80)) + "," + (10 + random.nextInt(80)) + ",0," + (i % 2);
        Instance instance = instance(rows);
        boolean[] allowed = new boolean[instance.boxes.length];
        for (int i = 0; i < allowed.length; i++) allowed[i] = instance.boxes[i].color.equals("0");
        GeneralBlock[] legacy = new BlockGenerator(instance).generateSingleBlock(true, allowed);
        var method = BeamSearch.class.getDeclaredMethod("sortInsertionBlocksByPriorityScore", GeneralBlock[].class);
        method.setAccessible(true);
        method.invoke(search(instance), (Object) legacy);
        LinkedHashSet<Integer> expected = new LinkedHashSet<>();
        for (GeneralBlock block : legacy) expected.add(block.component[0]);
        assertArrayEquals(expected.stream().mapToInt(Integer::intValue).toArray(),
                InsertionCandidateOrder.build(instance, allowed));
    }

    @Test void failedSingleBoardCheckDoesNotOpenAnotherBoard() throws Exception {
        Instance instance = instance("case,p,2,1,60,60,0,1");
        ExecutionResult result = search(instance).solveSingleBoardUntil(PackingDeadline.nowMillis() + 1000);
        assertEquals(1, result.solutions.size());
        assertFalse(result.complete);
        assertEquals(1, Arrays.stream(result.unplacedCounts).sum());
        assertEquals(1, result.solutions.get(0).getPlacedCuboid().size());
    }

    @Test void singleBoardSuccessRequiresActualPlacementOfAllPieces() throws Exception {
        Instance instance = instance("case,p,1,1,60,100,0,1", "case,o,1,0,40,100,0,1");
        ExecutionResult result = search(instance).solveSingleBoardUntil(PackingDeadline.nowMillis() + 1000);
        assertTrue(result.complete);
        assertEquals(1, result.solutions.size());
        assertEquals(2, result.solutions.get(0).getPlacedCuboid().size());
        assertEquals(0, Arrays.stream(result.unplacedCounts).sum());
    }

    @Test void directInsertionPreservesCoordinatesAndHonorsFixedOrientation() throws Exception {
        Instance instance = instance("case,p,1,1,60,100,0,1", "case,o,1,0,100,40,0,1");
        BoardStateSnapshot before = seed(instance);
        assertNull(search(instance).tryDirectInsertion(before, instance.boxes[1], PackingDeadline.nowMillis() + 1000));
        assertEquals(1, before.getPlacedCuboids().size());
        assertEquals(0, before.getPlacedCuboids().get(0).x);
    }

    @Test void directInsertionUsesOnlyAnAllowedRotatedOrientation() throws Exception {
        Instance instance = instance("case,p,1,1,60,100,0,1", "case,o,1,0,100,40,0,0");
        BoardStateSnapshot before = seed(instance);
        BoardStateSnapshot after = search(instance).tryDirectInsertion(before, instance.boxes[1], PackingDeadline.nowMillis() + 1000);
        assertNotNull(after);
        assertEquals(1, before.getPlacedCuboids().size());
        PlacedCuboid inserted = after.getPlacedCuboids().get(1);
        assertEquals(1, inserted.ortIdx);
        assertEquals(400, inserted.length);
        assertEquals(1000, inserted.width);
        assertEquals(0, after.getPlacedCuboids().get(0).x);
    }

    @Test void candidatePoolIsBuiltOnceAndMultipleCopiesAreConsumedExactlyOnce() throws Exception {
        Instance instance = instance("case,p,1,1,60,100,0,1", "case,o,2,0,40,50,0,1");
        ExecutionResult result = search(instance).packIntoExistingBoardsUntil(List.of(seed(instance)),
                new boolean[]{false, true}, PackingDeadline.nowMillis() + 1000);
        assertEquals(1, result.solutions.size());
        assertEquals(3, result.solutions.get(0).getPlacedCuboid().size());
        assertEquals(0, Arrays.stream(result.unplacedCounts).sum());
        assertEquals(1, result.insertionStatistics.candidatePoolBuilds);
        assertEquals(2, result.insertionStatistics.directSuccesses);
        assertEquals(0, result.insertionStatistics.repackAttempts);
        assertEquals(2, instance.boxes[1].count, "Canonical input counts must not be consumed");
    }

    @Test void expiredInsertionKeepsEverySeedAndAllUnplacedQuantities() throws Exception {
        Instance instance = instance("case,p,1,1,60,100,0,1", "case,o,2,0,40,50,0,1");
        ExecutionResult result = search(instance).packIntoExistingBoardsUntil(List.of(seed(instance)),
                new boolean[]{false, true}, PackingDeadline.nowMillis() - 1);
        assertEquals(1, result.solutions.size());
        assertEquals(1, result.solutions.get(0).getPlacedCuboid().size());
        assertEquals(2, Arrays.stream(result.unplacedCounts).sum());
        assertEquals(0, result.insertionStatistics.candidatePoolBuilds);
    }

    @Test void failedDirectFitFallsBackToRepackingWithoutLosingCanonicalItems() throws Exception {
        Instance instance = instance("case,p,1,1,100,20,0,1", "case,o,1,0,50,50,0,1");
        List<PlacedCuboid> placed = List.of(new PlacedCuboid(0, 400, 1000, 200, instance.boxes[0], 0));
        BoardStateSnapshot seed = new BoardStateSnapshot(placed,
                SpaceManager.calculateResidualSpaces(1000, 1000, placed));
        ExecutionResult result = search(instance).packIntoExistingBoardsUntil(List.of(seed),
                new boolean[]{false, true}, PackingDeadline.nowMillis() + 1000);
        assertEquals(1, result.solutions.size());
        assertEquals(2, result.solutions.get(0).getPlacedCuboid().size());
        assertEquals(0, Arrays.stream(result.unplacedCounts).sum());
        assertEquals(0, result.insertionStatistics.directSuccesses);
        assertEquals(1, result.insertionStatistics.repackSuccesses);
        assertSame(instance.boxes[0], result.solutions.get(0).getPlacedCuboid().get(0).box);
        assertEquals(400, seed.getPlacedCuboids().get(0).y, "Seed snapshot must remain unchanged");
    }
}
