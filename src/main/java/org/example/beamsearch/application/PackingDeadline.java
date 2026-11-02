package org.example.beamsearch.application;

import java.util.function.LongSupplier;

/**
 * 单案例排样的共享时钟和绝对截止时间。NFP 在此作用域之外单独计时。
 * 使用单调时钟计算经过时间，并为旧搜索接口提供同一基准的毫秒截止时间。
 */
public final class PackingDeadline implements AutoCloseable {
    private static final ThreadLocal<PackingDeadline> ACTIVE = new ThreadLocal<>();
    private final LongSupplier clock;
    private final long startNanos;
    private final long epochMillis;
    private final long limitMs;
    private String timeoutStage = "";

    private PackingDeadline(long limitMs, LongSupplier clock) {
        this.limitMs = Math.max(0L, limitMs);
        this.clock = clock;
        this.startNanos = clock.getAsLong();
        this.epochMillis = System.currentTimeMillis();
        ACTIVE.set(this);
    }

    /** 调用链只创建一个预算；协调器直接调用时自行创建，运行器调用时复用。 */
    public static PackingDeadline openIfAbsent(long limitMs) {
        return ACTIVE.get() == null ? new PackingDeadline(limitMs, System::nanoTime) : null;
    }

    /** 注入时钟用于确定性验证到时退出，测试无需等待真实时限。 */
    static PackingDeadline open(long limitMs, LongSupplier clock) {
        if (ACTIVE.get() != null) {
            throw new IllegalStateException("A packing deadline is already active.");
        }
        return new PackingDeadline(limitMs, clock);
    }

    public static PackingDeadline current() {
        return ACTIVE.get();
    }

    /** 搜索、插入和重排统一使用此毫秒时钟，防止系统校时改变实际预算。 */
    public static long nowMillis() {
        PackingDeadline budget = ACTIVE.get();
        return budget == null ? System.currentTimeMillis() : budget.epochMillis + budget.elapsedMs();
    }

    public long elapsedMs() {
        return Math.max(0L, (clock.getAsLong() - startNanos) / 1_000_000L);
    }

    public long limitMs() {
        return limitMs;
    }

    public long deadlineMillis() {
        return limitMs > Long.MAX_VALUE - epochMillis ? Long.MAX_VALUE : epochMillis + limitMs;
    }

    /** 首个超时阶段一经记录便保留，后续只执行结果整理和输出。 */
    public boolean expired(String stage) {
        if (elapsedMs() < limitMs) {
            return false;
        }
        if (timeoutStage.isEmpty()) {
            timeoutStage = stage;
        }
        return true;
    }

    public String timeoutStage() {
        return timeoutStage;
    }

    @Override
    public void close() {
        ACTIVE.remove();
    }
}
