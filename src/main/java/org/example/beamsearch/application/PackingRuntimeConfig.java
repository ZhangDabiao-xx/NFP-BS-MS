package org.example.beamsearch.application;

/**
 * 排样阶段使用的固定运行时预算。所有阶段共享同一截止时间，NFP 单独计时。
 *
 * <p>基准程序不读取 JVM 参数。需要调整预算时，统一修改本类的常量，保证所有
 * 案例都在相同条件下求解。</p>
 */
public final class PackingRuntimeConfig {

    /** 保留停用 Agent 的兼容覆盖键；不会主动调用 Agent。内部参数单位仍为毫秒。 */
    public static final String AGENT_EXPERIMENT_BUDGET_PROPERTY = "nfp.agent.packingBudgetMs";

    /** 手动配置入口：单案例完整排样预算，单位为秒（初排、插入、优化及下界均占用）。 */
    public static final long GLOBAL_PACKING_TIME_SECONDS = 300L;
    /** 初始排样每张板的束搜索上限，优先件和普通件均适用，单位为秒。 */
    public static final long INITIAL_BOARD_TIME_SECONDS = 1L;
    /** 为普通初排保留“普通件面积下界 × 单板初排上限 × 系数”的时间；只限制插入。 */
    public static final double ORDINARY_INITIAL_RESERVE_FACTOR = 2.0;
    /** 内部兼容毫秒接口，不再表示仅重排优化的预算。 */
    public static final long DEFAULT_TOTAL_SOLVE_TIME_MS = GLOBAL_PACKING_TIME_SECONDS * 1_000L;
    /** 动态 Beam Search 不限制最大宽度。 */
    public static final int DEFAULT_MAX_BEAM_WIDTH = Integer.MAX_VALUE;
    /** 保留原初排束宽上限；本次只统一计时，不改变该搜索宽度设置。 */
    public static final int DEFAULT_INITIAL_MAX_BEAM_WIDTH = Integer.MAX_VALUE;
    private PackingRuntimeConfig() {
    }

    /** 实验调用可沿用原有覆盖接口；基准入口未设置覆盖值，使用上方手动配置。 */
    public static long totalSolveTimeMs() {
        String value = System.getProperty(AGENT_EXPERIMENT_BUDGET_PROPERTY);
        if (value != null) {
            try {
                long configured = Long.parseLong(value);
                if (configured > 0) return configured;
            } catch (NumberFormatException ignored) {
                // Invalid external configuration must not make a packing run fail.
            }
        }
        return DEFAULT_TOTAL_SOLVE_TIME_MS;
    }

    /** @return 动态 Beam Search 可达到的最大宽度。 */
    public static int maxBeamWidth() {
        return DEFAULT_MAX_BEAM_WIDTH;
    }

    /** 初排沿用已有宽度控制，它不是单板或阶段时间配额。 */
    public static int initialMaxBeamWidth() {
        return DEFAULT_INITIAL_MAX_BEAM_WIDTH;
    }

    /** 内部搜索接口使用毫秒；对外配置和输出仍统一使用秒。 */
    public static long initialBoardTimeMs() {
        return INITIAL_BOARD_TIME_SECONDS * 1_000L;
    }

}
