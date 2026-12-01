package org.example.application;

import org.example.beamsearch.application.PackingConvergenceRecorder;

import java.io.IOException;
import java.nio.file.Path;

/**
 * 基准求解启动入口。
 *
 * <p>按案例依次执行 NFP 拼接、矩形化和优先级排样。</p>
 */
public final class BaselinePackingApplication {

    //运行次数
    private static final int number = 1;
    /**
     * 收敛统计开关：只有设为 true 才采样和输出 CSV，不影响纯矩形入口。
     */
    private static final boolean ENABLE_CONVERGENCE_STATISTICS = false;
    /**
     * 常规采样步长，单位为毫秒；历史最优刷新、减板及起止点不受步长限制。
     */
    private static final long CONVERGENCE_SAMPLE_INTERVAL_MS = 1_000L;
    /**
     * 统计输出根目录，每个案例在其同名子目录内输出优先件和普通件两个 CSV。
     */
    private static final Path CONVERGENCE_OUTPUT_DIRECTORY = Path.of("data", "irrectangle", "packingConvergence2");

    private BaselinePackingApplication() {
    }

    public static void main(String[] args) throws IOException {
        PackingConvergenceRecorder.Config statistics = new PackingConvergenceRecorder.Config(
                ENABLE_CONVERGENCE_STATISTICS, CONVERGENCE_SAMPLE_INTERVAL_MS, CONVERGENCE_OUTPUT_DIRECTORY);

        for (int i = 0; i < number; i++) {
            System.out.printf("完整混排 %d/%d%n", i + 1, number);
            Path DEFAULT_CASE_PATH = Path.of("data", "ALClass");
            /* 默认 NFP 输出目录。 */
            Path NFP_OUTPUT_DIRECTORY = Path.of("data", "irrectangle2", "ALClass", "test"+(i+1)+"_600s", "NPF");
            /* 默认混排输出目录；桥接文件保存在其 material/<案例名>/ 子目录。 */
            Path PACKING_OUTPUT_DIRECTORY = Path.of("data", "irrectangle2", "ALClass", "test"+(i+1)+"_600s", "Packing");
            run(DEFAULT_CASE_PATH, NFP_OUTPUT_DIRECTORY, PACKING_OUTPUT_DIRECTORY, statistics);
        }

    }

    /**
     * 启动前显示实际输出路径，方便确认结果位置，避免与旧结果目录混淆。
     */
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

}
