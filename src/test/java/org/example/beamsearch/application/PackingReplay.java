package org.example.beamsearch.application;

import java.nio.file.Path;

/** 实验专用源文件入口：固定组块后仅重放排样，可同时用于冻结的旧版和新版 JAR。 */
public final class PackingReplay {
    private PackingReplay() { }

    public static void main(String[] args) throws Exception {
        if (args.length != 4) throw new IllegalArgumentException("Usage: <nfp.txt> <input.json> <output> <packingMs>");
        Path nfp = Path.of(args[0]), input = Path.of(args[1]), output = Path.of(args[2]);
        // 在本次回放进程内覆盖排样预算。
        System.setProperty("packing.experiment.budgetMs", args[3]);
        // 历史实验 JAR 仍读取旧版覆盖键。
        System.setProperty("nfp.agent.packingBudgetMs", args[3]);
        NFPToBeamSearchBridge.packCase(nfp, input, output.resolve("material"), output.resolve("packing"), 0);
    }
}
