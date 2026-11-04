package org.example.application;

import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.example.beamsearch.application.PackingRuntimeConfig;
import org.example.nfp.NfpRoutingConfig;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/** 混排阶段间的来源记录；只读检查，不修改或重新生成拼接输入。 */
final class MixedStageFiles {
    private MixedStageFiles() { }

    static Path manifestPath(Path nfp) {
        return nfp.resolveSibling(nfp.getFileName() + ".stage.json");
    }

    static void writeManifest(Path input, Path nfp, long elapsedMs,
                              NfpRoutingConfig.Settings settings) throws IOException {
        JsonObject manifest = source(input, nfp);
        manifest.addProperty("nfpGenerationSeconds", elapsedMs / 1000.0);
        manifest.add("nfpSettings", new GsonBuilder().create().toJsonTree(settings));
        write(manifestPath(nfp), manifest);
    }

    static boolean verify(Path input, Path nfp) throws IOException {
        if (!Files.isRegularFile(nfp)) throw new IOException("NFP 拼接结果不存在: " + nfp);
        Path manifest = manifestPath(nfp);
        if (!Files.exists(manifest)) {
            System.out.println("历史 NFP 无来源清单，将记录本次输入哈希；请确认案例对应关系: " + nfp);
            return false;
        }
        try {
            JsonObject recorded = JsonParser.parseString(Files.readString(manifest)).getAsJsonObject();
            if (!recorded.get("caseSha256").getAsString().equals(hash(input))
                    || !recorded.get("nfpSha256").getAsString().equals(hash(nfp))) {
                throw new IOException("案例或 NFP 已变化，与来源清单不匹配: " + manifest);
            }
        } catch (RuntimeException failure) {
            throw new IOException("NFP 来源清单格式错误: " + manifest, failure);
        }
        return true;
    }

    static void writePackingInputs(Path input, Path nfp, Path packed, Path bridge,
                                    boolean reused) throws IOException {
        JsonObject record = source(input, nfp);
        record.addProperty("nfpReused", reused);
        record.addProperty("sourceManifestVerified", Files.isRegularFile(manifestPath(nfp)));
        record.addProperty("packingBudgetSeconds", PackingRuntimeConfig.totalSolveTimeMs() / 1000.0);
        record.addProperty("materialSha256", hash(bridge.resolve("material.csv")));
        record.addProperty("workpieceSha256", hash(bridge.resolve("workpiece")));
        record.addProperty("javaVersion", System.getProperty("java.version"));
        if (Files.isRegularFile(manifestPath(nfp))) {
            record.add("nfpSource", JsonParser.parseString(Files.readString(manifestPath(nfp))));
        }
        write(packed.resolve("stage-inputs.json"), record);
    }

    private static JsonObject source(Path input, Path nfp) throws IOException {
        JsonObject record = new JsonObject();
        record.addProperty("schemaVersion", "1.0");
        record.addProperty("caseFile", input.toAbsolutePath().normalize().toString());
        record.addProperty("caseSha256", hash(input));
        record.addProperty("nfpFile", nfp.toAbsolutePath().normalize().toString());
        record.addProperty("nfpSha256", hash(nfp));
        return record;
    }

    private static String hash(Path path) throws IOException {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            try (var stream = Files.newInputStream(path)) {
                byte[] buffer = new byte[8192];
                int size;
                while ((size = stream.read(buffer)) != -1) digest.update(buffer, 0, size);
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static void write(Path path, JsonObject value) throws IOException {
        Files.writeString(path, new GsonBuilder().setPrettyPrinting().create().toJson(value));
    }
}
