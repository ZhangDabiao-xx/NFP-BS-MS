package org.example.application;

import org.example.beamsearch.application.PackingConvergenceRecorder;

import java.io.IOException;
import java.nio.file.Path;

/**
 * 基准求解启动入口。
 *
 * <p>该入口始终执行固定的 NFP 与优先级排样算法，不读取任何 Agent 配置，也不会产生
 * Agent 实验结果。它是所有优化实验进行效果比较时的唯一基线。</p>
 */
public final class BaselinePackingApplication {
    private static final Path DEFAULT_CASE_PATH = Path.of("data", "ALClass");
    /** 默认 NFP 输出目录；无参数或只指定输入时使用，三个参数可显式覆盖。 */
    private static final Path NFP_OUTPUT_DIRECTORY = Path.of("data", "irrectangle", "ALClass","ALClass_600s", "NFP");
    /** 默认混排输出目录；桥接文件保存在其 material/<案例名>/ 子目录。 */
    private static final Path PACKING_OUTPUT_DIRECTORY = Path.of("data", "irrectangle", "ALClass","ALClass_600s", "Packing");

    /** 收敛统计开关：只有设为 true 才采样和输出 CSV，不影响纯矩形入口。 */
    private static final boolean ENABLE_CONVERGENCE_STATISTICS = false;
    /** 常规采样步长，单位为毫秒；历史最优刷新、减板及起止点不受步长限制。 */
    private static final long CONVERGENCE_SAMPLE_INTERVAL_MS = 1_000L;
    /** 统计输出根目录，每个案例在其同名子目录内输出优先件和普通件两个 CSV。 */
    private static final Path CONVERGENCE_OUTPUT_DIRECTORY = Path.of("data", "irrectangle", "packingConvergence2");

    private BaselinePackingApplication() {
    }

    public static void main(String[] args) throws IOException {
        PackingConvergenceRecorder.Config statistics = new PackingConvergenceRecorder.Config(
                ENABLE_CONVERGENCE_STATISTICS, CONVERGENCE_SAMPLE_INTERVAL_MS, CONVERGENCE_OUTPUT_DIRECTORY);
        switch (args.length) {
            case 0 -> run(DEFAULT_CASE_PATH, NFP_OUTPUT_DIRECTORY, PACKING_OUTPUT_DIRECTORY, statistics);
            case 1 -> run(Path.of(args[0]), NFP_OUTPUT_DIRECTORY, PACKING_OUTPUT_DIRECTORY, statistics);
            case 3 -> run(Path.of(args[0]), Path.of(args[1]), Path.of(args[2]), statistics);
            default -> printUsage();
        }
    }

    /** 启动前显示实际输出路径，方便确认结果位置，避免与旧结果目录混淆。 */
    private static void run(Path input, Path nfpOutput, Path packingOutput,
                            PackingConvergenceRecorder.Config statistics) throws IOException {
        System.out.println("输入路径: " + input.toAbsolutePath().normalize());
        System.out.println("NFP 输出路径: " + nfpOutput.toAbsolutePath().normalize());
        System.out.println("混排输出路径: " + packingOutput.toAbsolutePath().normalize());
        if (statistics.enabled()) {
            System.out.println("收敛统计输出路径: " + statistics.outputRoot().toAbsolutePath().normalize());
        }
        PackingPipeline.run(input, nfpOutput, packingOutput, statistics);
    }

    private static void printUsage() {
        System.err.println("用法:");
        System.err.println("  BaselinePackingApplication [caseJsonFileOrDirectory]");
        System.err.println("  BaselinePackingApplication <caseJsonFileOrDirectory> <nfpOutputDirectory> <packingOutputDirectory>");
    }
}
