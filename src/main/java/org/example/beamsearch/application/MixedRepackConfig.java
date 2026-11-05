package org.example.beamsearch.application;

/** 混排优先/普通优化共用的调度参数；纯矩形原优化器不读取本类。时间配置均为秒。 */
public final class MixedRepackConfig {
    private MixedRepackConfig() { }

    public static final int RECEIVER_POOL_SIZE = 12;
    public static final int MAX_TRIPLE_CANDIDATES = 24;
    public static final double STAGNATION_BUDGET_FRACTION = 0.05;
    public static final double MIN_STAGNATION_SECONDS = 0.5;
    public static final double MAX_STAGNATION_SECONDS = 5.0;
    /** 到这一预算比例时必须试探大邻域，不受完整扫描轮数限制。 */
    public static final double FIRST_LARGE_PROBE_FRACTION = 0.20;
    public static final double DONOR_SLICE_SECONDS = 1.5;
    public static final double DONOR_BUDGET_FRACTION = 0.05;
    public static final double PAIR_ATTEMPT_SECONDS = 0.20;
    public static final double TRIPLE_ATTEMPT_SECONDS = 0.50;
    /** 实际搜索耗时份额，不按调用次数分配。 */
    public static final double INITIAL_LARGE_TIME_SHARE = 0.30;
    public static final double MIN_LARGE_TIME_SHARE = 0.15;
    public static final double MAX_LARGE_TIME_SHARE = 0.50;
    /** 完整解等效矩形板数至少改善此值才重置停滞时钟，微小改善仍可存档。 */
    public static final double SIGNIFICANT_EQUIVALENT_IMPROVEMENT = 1e-5;
    public static final int MAX_STAGNANT_SWEEPS = 20;
    public static final double EARLY_STOP_BUDGET_FRACTION = 0.25;

    public static long milliseconds(double seconds) {
        return Math.max(1L, (long) (seconds * 1000));
    }
}
