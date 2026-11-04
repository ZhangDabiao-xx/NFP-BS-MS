package org.example.application;

import org.example.nfp.NfpRoutingConfig;

import java.nio.file.Path;

/** 混排实验入口一：只求解 NFP；可在 IDE 修改配置或通过参数指定独立实验目录。 */
public final class NfpOnlyApplication {
    private static final Path INPUT_PATH = Path.of("data", "inputData3");
    private static final Path OUTPUT_DIRECTORY = Path.of("data", "irrectangle2", "test_nfp");
    // 修改 NFP 路线、束宽、预算等时，只需在这里传入另一份 Settings。
    private static final NfpRoutingConfig.Settings SETTINGS = NfpRoutingConfig.defaults();

    private NfpOnlyApplication() { }

    public static void main(String[] args) throws Exception {
        if (args.length != 0 && args.length != 2) {
            throw new IllegalArgumentException("用法: NfpOnlyApplication [<案例JSON或目录> <NFP输出目录>]");
        }
        Path input = args.length == 0 ? INPUT_PATH : Path.of(args[0]);
        Path output = args.length == 0 ? OUTPUT_DIRECTORY : Path.of(args[1]);
        System.out.println("仅 NFP 输入: " + input.toAbsolutePath().normalize());
        System.out.println("NFP 输出: " + output.toAbsolutePath().normalize());
        PackingPipeline.runNfp(input, output, SETTINGS);
    }
}
