package org.example.nfp;

import java.util.Locale;

/** 大规模路线的独立配置，不修改旧路线或矩形排样参数。时间对外均使用秒。 */
public final class NfpRoutingConfig {
    public enum Mode { AUTO, LEGACY, LARGE_SCALE }
    public static final Mode MODE = Mode.AUTO;
    /** 按原始工件的几何非矩形数统计；严格大于阈值才切换。 */
    public static final int IRREGULAR_THRESHOLD = 95;
    public static final int BEAM_WIDTH = 4;
    public static final double TOTAL_TIME_SECONDS = 300;
    public static final double ROOT_TIME_SECONDS = 5;
    public static final long CACHE_ESTIMATED_BYTES = 64L * 1024 * 1024;

    private NfpRoutingConfig() { }

    /** 基准实验可显式传入一份不可变配置，不修改进程全局状态。 */
    public record Settings(Mode mode, int threshold, int width, int rootItemLimit, int childItemLimit,
                           int positionsPerPair, int sampledPositionsPerPair, int maxMembers,
                           long cacheEstimatedBytes, int cacheEntries,
                           double totalSeconds, double rootSeconds) {
        public Settings {
            if (mode == null || threshold < 0 || width < 1 || width > 16 || rootItemLimit < 1
                    || childItemLimit < 1 || positionsPerPair < 1 || sampledPositionsPerPair < 1
                    || maxMembers < 2 || maxMembers > Block.MAX_MEMBER_COUNT || cacheEstimatedBytes < 0
                    || cacheEntries < 0 || !Double.isFinite(totalSeconds) || totalSeconds < 0
                    || !Double.isFinite(rootSeconds) || rootSeconds < 0) {
                throw new IllegalArgumentException("Invalid large-scale NFP settings.");
            }
        }

        public Settings withModeAndTime(Mode selectedMode, double seconds) {
            return new Settings(selectedMode, threshold, width, rootItemLimit, childItemLimit,
                    positionsPerPair, sampledPositionsPerPair, maxMembers, cacheEstimatedBytes,
                    cacheEntries, seconds, Math.min(rootSeconds, seconds));
        }
    }

    public static Settings defaults() {
        // 只用于明确强制路线；不触发现有停用 Agent。
        Mode selected = Mode.valueOf(System.getProperty("nfp.route", MODE.name()).toUpperCase(Locale.ROOT));
        return new Settings(selected, IRREGULAR_THRESHOLD, BEAM_WIDTH, 32, 16, 2, 512,
                Block.MAX_MEMBER_COUNT, CACHE_ESTIMATED_BYTES, 4096, TOTAL_TIME_SECONDS, ROOT_TIME_SECONDS);
    }
}
