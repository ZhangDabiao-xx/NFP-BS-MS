package org.example.application;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.example.beamsearch.application.LoadingTestRun;
import org.example.beamsearch.application.PackingConvergenceRecorder;
import org.example.beamsearch.application.PackingRuntimeConfig;
import org.example.nfp.NfpRoutingConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class MixedPackingStagesTest {
    @TempDir Path temporary;

    @Test
    void splitAndJointRunsUseSameNfpAndPackingInputs() throws Exception {
        Path input = input("sample");
        Path frozen = temporary.resolve("frozen");
        PackingPipeline.runNfp(input, frozen);
        Path nfp = frozen.resolve("sample.txt");
        String original = Files.readString(nfp);
        assertTrue(Files.isRegularFile(MixedStageFiles.manifestPath(nfp)));
        assertFalse(Files.exists(frozen.resolve("sample/optimized.csv")));

        Path split = temporary.resolve("split");
        MixedPackingOnlyApplication.run(input, frozen, split, 10L,
                new PackingConvergenceRecorder.Config(true, 1000L, split.resolve("convergence")));
        assertEquals(original, Files.readString(nfp), "packing-only must never rewrite NFP");
        JsonObject splitReport = read(split.resolve("sample/report/run-report.json"));
        assertFalse(Files.exists(split.resolve("sample/llm")));
        assertTrue(splitReport.get("complete").getAsBoolean());
        assertTrue(splitReport.getAsJsonObject("verification").get("passed").getAsBoolean());
        assertEquals(0.0, splitReport.getAsJsonObject("timingSeconds").get("nfpStitching").getAsDouble());
        assertEquals(10.0, splitReport.getAsJsonObject("timingSeconds").get("globalPackingLimit").getAsDouble());
        assertTrue(Files.isRegularFile(split.resolve("sample/polygons.json")));
        assertTrue(Files.isRegularFile(split.resolve("convergence/sample/priority_optimization.csv")));

        Path joint = temporary.resolve("joint");
        String budgetKey = PackingRuntimeConfig.PACKING_BUDGET_PROPERTY;
        String previous = System.getProperty(budgetKey);
        try {
            System.setProperty(budgetKey, "10000");
            PackingPipeline.run(input, temporary.resolve("joint-nfp"), joint);
        } finally {
            if (previous == null) System.clearProperty(budgetKey);
            else System.setProperty(budgetKey, previous);
        }
        JsonObject splitInputs = read(split.resolve("sample/stage-inputs.json"));
        JsonObject jointInputs = read(joint.resolve("sample/stage-inputs.json"));
        for (String field : new String[]{"nfpSha256", "materialSha256", "workpieceSha256"}) {
            assertEquals(splitInputs.get(field), jointInputs.get(field));
        }
        assertTrue(splitInputs.get("nfpReused").getAsBoolean());
        assertTrue(splitInputs.get("sourceManifestVerified").getAsBoolean());
        assertFalse(jointInputs.get("nfpReused").getAsBoolean());
        assertEquals(Files.readString(split.resolve("sample/optimized.csv")),
                Files.readString(joint.resolve("sample/optimized.csv")));
        assertThrows(IOException.class, () -> PackingPipeline.runNfp(input, frozen));
        assertThrows(IOException.class, () -> PackingPipeline.runPacking(input, frozen, split, null));
    }

    @Test
    void mixedEntrypointsReportRealAreasForEqualBoundingRectangles() throws Exception {
        Path input = temporary.resolve("same-bounds.json");
        Files.writeString(input, """
                {"items":[
                  {"id":"largeL","BackFrontPriority":true,"centPt":[5,5],
                   "points":[[0,0],[10,0],[10,5],[5,5],[5,10],[0,10]],"rotate":[0,90],"smallItem":false},
                  {"id":"smallL","BackFrontPriority":true,"centPt":[5,5],
                   "points":[[0,0],[10,0],[10,2],[2,2],[2,10],[0,10]],"rotate":[0,90],"smallItem":false}],
                 "plates":[{"width":10.25,"height":10.25}]}
                """);
        Path nfp = temporary.resolve("same-bounds-nfp");
        Path joint = temporary.resolve("same-bounds-joint");
        PackingPipeline.run(input, nfp, joint);
        Path split = temporary.resolve("same-bounds-split");
        MixedPackingOnlyApplication.run(input, nfp, split, 10L, null);

        Path largeNfp = temporary.resolve("large-nfp");
        PackingPipeline.runNfp(input, largeNfp,
                NfpRoutingConfig.defaults().withModeAndTime(NfpRoutingConfig.Mode.LARGE_SCALE, 0));
        Path largeSplit = temporary.resolve("large-split");
        MixedPackingOnlyApplication.run(input, largeNfp, largeSplit, 10L, null);

        double boardArea = 10.25 * 10.25;
        for (Path root : new Path[]{joint, split, largeSplit}) {
            Path output = root.resolve("same-bounds");
            JsonObject report = read(output.resolve("report/run-report.json"));
            assertTrue(report.get("complete").getAsBoolean());
            assertTrue(report.get("physicalAreaConservationVerified").getAsBoolean());
            assertEquals(111.0, report.get("actualTotalWorkpieceArea").getAsDouble(), 1e-10);
            assertEquals(2 * boardArea, report.get("actualTotalBoardArea").getAsDouble(), 1e-10);
            assertEquals(111.0 / (2 * boardArea), report.get("U_act").getAsDouble(), 1e-10);
            assertEquals(111.0 / (boardArea + 36), report.get("U_eq").getAsDouble(), 1e-10);

            var rows = Files.readAllLines(output.resolve("optimized.csv"));
            assertTrue(rows.get(0).contains("ActualArea_mm2"));
            assertEquals(3, rows.size());
            for (String row : rows.subList(1, rows.size())) {
                String[] cells = row.split(",");
                assertEquals(cells[3].equals("largeL") ? 75.0 : 36.0, Double.parseDouble(cells[9]), 1e-10);
            }
            var boardRows = Files.readAllLines(output.resolve("statistics.csv"));
            for (String row : boardRows.subList(1, boardRows.size())) {
                String[] cells = row.split(",");
                assertEquals(13, cells.length);
                assertEquals(boardArea, Double.parseDouble(cells[4]), 1e-10);
                assertEquals(boardArea - Double.parseDouble(cells[6]), Double.parseDouble(cells[8]), 1e-10);
            }
            String total = Files.readString(output.resolve("total.txt"));
            assertTrue(total.contains("Placed workpiece area (mm^2): 111.0"));
            assertTrue(total.contains("Actual utilization U_act"));
            assertTrue(total.contains("Equivalent utilization U_eq"));
            assertFalse(total.contains("actual board utilization U_b"));
            assertTrue(Files.readString(output.resolve("orderId/container1.txt")).contains("actual board utilization U_b"));
        }
    }

    @Test
    void repeatedAndRotatedPhysicalCopiesKeepTheirInputAreaAndDimensions() throws Exception {
        Path material = temporary.resolve("material.csv");
        Files.writeString(material, "Color,Length,Width,Grain\n1,10,10,0\n");
        Path pieces = temporary.resolve("workpiece");
        Files.writeString(pieces, """
                BatchNo,UPI,Qty,Color,Length,Width,IsSpecial,Rotatable,ActualWorkpieceArea
                fixture,repeated,2,1,8,6,0,0,40
                fixture,swapped,1,1,6,8,0,0,30
                """);
        Path out = Files.createDirectory(temporary.resolve("copies"));
        LoadingTestRun.runWithImprove(material.toString(), pieces.toString(), out.toString());

        JsonObject report = read(out.resolve("report/run-report.json"));
        assertTrue(report.get("physicalAreaConservationVerified").getAsBoolean());
        assertEquals(110.0, report.get("actualTotalWorkpieceArea").getAsDouble(), 1e-10);
        assertEquals(3, report.get("boardCount").getAsInt());
        var rows = Files.readAllLines(out.resolve("optimized.csv"));
        int repeated = 0;
        int swapped = 0;
        for (String row : rows.subList(1, rows.size())) {
            String[] fields = row.split(",");
            if (fields[3].equals("repeated")) {
                repeated++;
                assertEquals(8.0, Double.parseDouble(fields[7]));
                assertEquals(6.0, Double.parseDouble(fields[8]));
                assertEquals(40.0, Double.parseDouble(fields[9]));
            } else {
                assertEquals("swapped", fields[3]);
                swapped++;
                assertEquals(6.0, Double.parseDouble(fields[7]));
                assertEquals(8.0, Double.parseDouble(fields[8]));
                assertEquals(30.0, Double.parseDouble(fields[9]));
            }
        }
        assertEquals(2, repeated);
        assertEquals(1, swapped);
    }

    @Test
    void modifiedSourceOrResultIsRejectedBeforePacking() throws Exception {
        Path input = input("sample");
        Path frozen = temporary.resolve("frozen");
        PackingPipeline.runNfp(input, frozen);
        String source = Files.readString(input);
        Files.writeString(input, source + "\n");
        Path output = temporary.resolve("out");
        assertThrows(IOException.class, () -> PackingPipeline.runPacking(input, frozen, output, null));
        assertFalse(Files.exists(output));
        Files.writeString(input, source);
        Files.writeString(frozen.resolve("sample.txt"), "changed");
        assertThrows(IOException.class, () -> PackingPipeline.runPacking(input, frozen, output, null));
    }

    @Test
    void missingBatchResultDoesNotStartEarlierCasesOrGenerateNfp() throws Exception {
        Path first = input("a");
        Path frozen = temporary.resolve("frozen");
        PackingPipeline.runNfp(first, frozen);
        input("b");
        Path output = temporary.resolve("out");
        assertThrows(IOException.class, () -> PackingPipeline.runPacking(first.getParent(), frozen, output, null));
        assertFalse(Files.exists(output));
        assertFalse(Files.exists(frozen.resolve("b.txt")));
    }

    @Test
    void missingNfpDirectoryReportsMissingPathInsteadOfParentOverlap() throws Exception {
        Path input = input("sample");
        Path missing = temporary.resolve("experiments/missing-nfp");
        Path output = temporary.resolve("experiments/packing");
        IOException failure = assertThrows(IOException.class,
                () -> PackingPipeline.runPacking(input, missing, output));
        assertTrue(failure.getMessage().contains("NFP 输入路径不存在"));
        assertTrue(failure.getMessage().contains(missing.toAbsolutePath().toString()));
        assertFalse(Files.exists(output));
    }

    @Test
    void oldNfpWithoutManifestCanBeReusedAndIsClearlyMarked() throws Exception {
        Path input = input("sample");
        Path frozen = temporary.resolve("frozen");
        PackingPipeline.runNfp(input, frozen);
        Path nfp = frozen.resolve("sample.txt");
        Files.delete(MixedStageFiles.manifestPath(nfp));
        Path output = temporary.resolve("old-result");
        MixedPackingOnlyApplication.run(input, nfp, output, 1L, null);
        assertFalse(read(output.resolve("sample/stage-inputs.json"))
                .get("sourceManifestVerified").getAsBoolean());
        assertFalse(Files.exists(MixedStageFiles.manifestPath(nfp)));
    }

    @Test
    void budgetOverrideIsRestoredOnFailureAndInvalidValuesFailEarly() throws Exception {
        String key = PackingRuntimeConfig.PACKING_BUDGET_PROPERTY;
        String previous = System.getProperty(key);
        System.setProperty(key, "7777");
        try {
            Path input = input("sample");
            assertThrows(IOException.class, () -> MixedPackingOnlyApplication.run(input,
                    temporary.resolve("missing"), temporary.resolve("output"), 1L, null));
            assertEquals("7777", System.getProperty(key));
            assertThrows(IllegalArgumentException.class, () -> MixedPackingOnlyApplication.run(input,
                    temporary.resolve("missing"), temporary.resolve("output"), 0L, null));
            assertEquals("7777", System.getProperty(key));
        } finally {
            if (previous == null) System.clearProperty(key);
            else System.setProperty(key, previous);
        }
    }

    @Test
    void explicitNfpSettingsAreRecordedAndOutputCannotTouchFrozenDirectory() throws Exception {
        Path input = input("sample");
        Path frozen = temporary.resolve("frozen");
        var settings = NfpRoutingConfig.defaults().withModeAndTime(NfpRoutingConfig.Mode.LARGE_SCALE, 0);
        PackingPipeline.runNfp(input, frozen, settings);
        assertEquals("LARGE_SCALE", read(frozen.resolve("sample.txt.stage.json"))
                .getAsJsonObject("nfpSettings").get("mode").getAsString());
        assertThrows(IOException.class, () -> PackingPipeline.runPacking(input, frozen, frozen.resolve("out"), null));
        assertThrows(IOException.class, () -> PackingPipeline.runPacking(input, frozen, temporary, null));
    }

    private Path input(String name) throws IOException {
        Path directory = temporary.resolve("cases");
        Files.createDirectories(directory);
        Path file = directory.resolve(name + ".json");
        Files.writeString(file, """
                {"items":[
                  {"id":"p","BackFrontPriority":true,"centPt":[20,10],
                   "points":[[0,0],[40,0],[40,10],[20,10],[20,20],[0,20]],"rotate":[0,90],"smallItem":false},
                  {"id":"o","BackFrontPriority":false,"centPt":[10,10],
                   "points":[[0,0],[20,0],[20,20],[0,20]],"rotate":[0,90],"smallItem":false}],
                 "plates":[{"width":100,"height":100}]}
                """);
        return file;
    }

    private JsonObject read(Path file) throws IOException {
        return JsonParser.parseString(Files.readString(file)).getAsJsonObject();
    }
}
