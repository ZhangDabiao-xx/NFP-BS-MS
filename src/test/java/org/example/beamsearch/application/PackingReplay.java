package org.example.beamsearch.application;

import java.nio.file.Path;

/** 实验专用源文件入口：固定组块后仅重放排样，可同时用于冻结的旧版和新版 JAR。 */
public final class PackingReplay {
    private PackingReplay() { }

    public static void main(String[] args) throws Exception {
        if (args.length != 4) throw new IllegalArgumentException("Usage: <nfp.txt> <input.json> <output> <packingMs>");
        Path nfp = Path.of(args[0]), input = Path.of(args[1]), output = Path.of(args[2]);
        // 仅覆盖本实验 JVM 的预算，不调用 Agent，也不修改正式入口配置。
        System.setProperty(PackingRuntimeConfig.AGENT_EXPERIMENT_BUDGET_PROPERTY, args[3]);
        NFPToBeamSearchBridge.packCase(nfp, input, output.resolve("material"), output.resolve("packing"), 0);
    }
}
