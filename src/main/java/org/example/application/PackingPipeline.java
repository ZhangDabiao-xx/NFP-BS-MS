package org.example.application;

import org.example.beamsearch.application.NFPToBeamSearchBridge;
import org.example.beamsearch.application.PackingConvergenceRecorder;
import org.example.nfp.NfpRoutingConfig;
import org.example.nfp.NfpStitchingRouter;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 确定性的基准求解编排：依次完成 NFP 拼接、矩形化转换和优先级排样。
 *
 * <p>程序只需要案例路径。案例路径既可以是单个 JSON 文件，也可以是包含多个
 * JSON 案例的目录。完整混排、仅 NFP、复用 NFP 排样共用下面的阶段实现。
 * 中间 {@code material.csv} 与 {@code workpiece} 文件统一写入
 * {@code <packingResultDirectory>/material/<caseName>/}。</p>
 */
public final class PackingPipeline {
    /** NFP 拼接结果目录名称。 */
    private static final String NFP_RESULT_DIRECTORY_NAME = "test1_300s";
    /** 矩形排样结果目录名称。 */
    private static final String PACKING_RESULT_DIRECTORY_NAME = "test1_300s";
    /** NFP 到排样的中间文件目录名称。 */
    private static final String BRIDGE_DIRECTORY_NAME = "material";

    private PackingPipeline() {
    }

    /**
     * 对一个案例文件或案例目录执行完整流程，并根据案例路径自动创建两个结果目录。
     *
     * @param casePath 单个案例 JSON 文件，或包含多个案例 JSON 文件的目录。
     * @throws IOException 当案例输入不可用或自动创建的结果目录无法读写时抛出。
     */
    public static void run(Path casePath) throws IOException {
        run(casePath, null);
    }

    /** 只有混合入口显式传入启用配置时，才为每个案例采集收敛数据。 */
    public static void run(Path casePath, PackingConvergenceRecorder.Config statistics) throws IOException {
        OutputDirectories outputDirectories = resolveOutputDirectories(casePath);
        run(casePath, outputDirectories.nfpResultDirectory(), outputDirectories.packingResultDirectory(), statistics);
    }

    /**
     * 对一个案例文件或案例目录执行完整的 NFP 拼接和矩形排样流程。
     *
     * @param casePath 单个案例 JSON 文件，或包含多个案例 JSON 文件的目录。
     * @param nfpResultDirectory NFP 拼接结果目录；每个案例输出同名 {@code .txt} 文件。
     * @param packingResultDirectory 排样结果目录；每个案例输出同名子目录和中间 bridge 文件。
     * @throws IOException 当任一案例的输入、NFP 输出或排样输出不可用时抛出。
     */
    public static void run(Path casePath,
                           Path nfpResultDirectory,
                           Path packingResultDirectory) throws IOException {
        run(casePath, nfpResultDirectory, packingResultDirectory, null);
    }

    /** 保留原有无统计入口；统计文件独立写入配置指定目录，不改变排样输出路径。 */
    public static void run(Path casePath,
                           Path nfpResultDirectory,
                           Path packingResultDirectory,
                           PackingConvergenceRecorder.Config statistics) throws IOException {
        Files.createDirectories(nfpResultDirectory);
        Files.createDirectories(packingResultDirectory);
        List<Path> caseJsonFiles = resolveCaseJsonFiles(casePath);
        if (caseJsonFiles.isEmpty()) {
            throw new IOException("未生成任何 NFP 拼接结果。");
        }

        for (Path caseJsonFile : caseJsonFiles) {
            NfpStageResult nfp = stitchCase(caseJsonFile, nfpResultDirectory, NfpRoutingConfig.defaults());
            packCase(caseJsonFile, nfp.resultFile(), packingResultDirectory, statistics, nfp.elapsedMs(), false);
        }
    }

    /** 只执行混排的 NFP 阶段；新实验禁止覆盖已有的同名拼接结果。 */
    public static void runNfp(Path casePath, Path output) throws IOException {
        runNfp(casePath, output, NfpRoutingConfig.defaults());
    }

    /** 显式配置只作用于此次 NFP 实验，不改变正式路线的默认参数。 */
    public static void runNfp(Path casePath, Path output, NfpRoutingConfig.Settings settings) throws IOException {
        List<Path> cases = requireCases(casePath);
        for (Path input : cases) {
            Path result = output.resolve(caseName(input) + ".txt");
            if (Files.exists(result) || Files.exists(MixedStageFiles.manifestPath(result))) {
                throw new IOException("请使用新的 NFP 输出目录，已有结果: " + result);
            }
        }
        for (Path input : cases) {
            stitchCase(input, output, settings);
        }
    }

    /** 只执行混排的矩形化及排样阶段，绝不补算缺失的 NFP。单案例也可直接指定 TXT。 */
    public static void runPacking(Path casePath, Path nfpPath, Path output) throws IOException {
        runPacking(casePath, nfpPath, output, null);
    }

    /** 可选统计只覆盖排样阶段，NFP 输入始终只读。 */
    public static void runPacking(Path casePath, Path nfpPath, Path output,
                                  PackingConvergenceRecorder.Config statistics) throws IOException {
        List<Path> cases = requireCases(casePath);
        if (!Files.isDirectory(nfpPath) && !Files.isRegularFile(nfpPath)) {
            throw new IOException("NFP 输入路径不存在或不是可读取的文件/目录: "
                    + nfpPath.toAbsolutePath().normalize());
        }
        if (Files.isRegularFile(nfpPath) && cases.size() != 1) {
            throw new IOException("单个 NFP 文件只能对应一个案例。");
        }
        Path nfpRoot = (Files.isDirectory(nfpPath) ? nfpPath : nfpPath.toAbsolutePath().getParent())
                .toAbsolutePath().normalize();
        Path outputRoot = output.toAbsolutePath().normalize();
        if (outputRoot.startsWith(nfpRoot) || nfpRoot.startsWith(outputRoot)) {
            throw new IOException("NFP 输入目录与排样输出目录必须相互独立。");
        }
        List<Path> results = new ArrayList<>();
        // 整批预检查，防止运行一部分后才发现案例缺失或输入不匹配。
        for (Path input : cases) {
            Path result = Files.isDirectory(nfpPath) ? nfpPath.resolve(caseName(input) + ".txt") : nfpPath;
            MixedStageFiles.verify(input, result);
            if (Files.exists(output.resolve(caseName(input)))) {
                throw new IOException("请使用新的排样输出目录，已有案例: " + output.resolve(caseName(input)));
            }
            results.add(result);
        }
        for (int index = 0; index < cases.size(); index++) {
            // 复用 NFP 的本次耗时为零；历史生成时间仅保存在来源清单，不能加入本次总时间。
            packCase(cases.get(index), results.get(index), output, statistics, 0L, true);
        }
    }

    private static NfpStageResult stitchCase(Path input, Path output,
                                             NfpRoutingConfig.Settings settings) throws IOException {
        long started = System.nanoTime();
        Path result = NfpStitchingRouter.stitchCase(input, output, settings);
        long elapsedMs = Math.max(0L, (System.nanoTime() - started) / 1_000_000L);
        if (result == null || !Files.isRegularFile(result)) {
            throw new IOException("NFP 拼接结果不存在: " + result);
        }
        MixedStageFiles.writeManifest(input, result, elapsedMs, settings);
        System.out.printf(Locale.ROOT, "NFP stitching stage time: %.3fs%n", elapsedMs / 1000.0);
        return new NfpStageResult(result, elapsedMs);
    }

    private static void packCase(Path input, Path nfp, Path output,
                                 PackingConvergenceRecorder.Config statistics, long nfpMs,
                                 boolean reused) throws IOException {
        MixedStageFiles.verify(input, nfp);
        try (PackingConvergenceRecorder ignored = PackingConvergenceRecorder.openCase(statistics, caseName(input))) {
            Path packed = NFPToBeamSearchBridge.packCase(nfp, input, output.resolve(BRIDGE_DIRECTORY_NAME), output, nfpMs);
            MixedStageFiles.writePackingInputs(input, nfp, packed, output.resolve(BRIDGE_DIRECTORY_NAME)
                    .resolve(caseName(input)), reused);
            System.out.println("案例处理结束: " + input.getFileName() + " -> " + packed);
        }
    }

    private static List<Path> requireCases(Path input) throws IOException {
        List<Path> cases = resolveCaseJsonFiles(input);
        if (cases.isEmpty()) throw new IOException("没有找到案例 JSON: " + input);
        return cases;
    }

    static String caseName(Path input) {
        String name = input.getFileName().toString();
        return name.substring(0, name.lastIndexOf('.'));
    }

    private record NfpStageResult(Path resultFile, long elapsedMs) { }

    /** 将单文件或目录输入规范化成稳定排序的案例 JSON 列表。 */
    private static List<Path> resolveCaseJsonFiles(Path casePath) throws IOException {
        if (Files.isRegularFile(casePath)) {
            if (!casePath.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".json")) {
                throw new IOException("案例文件必须是 .json: " + casePath);
            }
            return List.of(casePath);
        }
        if (!Files.isDirectory(casePath)) {
            throw new IOException("案例路径既不是文件也不是目录: " + casePath);
        }
        try (var files = Files.list(casePath)) {
            return files.filter(Files::isRegularFile)
                    .filter(path -> path.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".json"))
                    .sorted()
                    .toList();
        }
    }

    /**
     * 根据输入案例文件或目录推导自动创建的 NFP 与排样结果目录。
     *
     * @param casePath 单个 JSON 文件，或包含 JSON 案例的目录。
     * @return 自动推导出的 NFP 和排样结果目录。
     * @throws IOException 当案例路径不存在，或无法确定案例目录时抛出。
     */
    private static OutputDirectories resolveOutputDirectories(Path casePath) throws IOException {
        if (casePath == null || !Files.exists(casePath)) {
            throw new IOException("案例路径不存在: " + casePath);
        }
        Path caseDirectory = Files.isDirectory(casePath) ? casePath : casePath.getParent();
        if (caseDirectory == null) {
            throw new IOException("无法根据案例路径确定输出目录: " + casePath);
        }
        Path outputParentDirectory = caseDirectory.getParent() == null ? caseDirectory : caseDirectory.getParent();
        return new OutputDirectories(
                outputParentDirectory.resolve(NFP_RESULT_DIRECTORY_NAME),
                outputParentDirectory.resolve(PACKING_RESULT_DIRECTORY_NAME));
    }

    /**
     * 自动推导出的两个结果目录。
     *
     * @param nfpResultDirectory NFP 拼接文本结果目录。
     * @param packingResultDirectory 矩形排样结果目录。
     */
    private record OutputDirectories(Path nfpResultDirectory, Path packingResultDirectory) {
    }
}
