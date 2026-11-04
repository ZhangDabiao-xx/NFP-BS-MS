package org.example.beamsearch.common;

import java.util.LinkedHashMap;
import java.util.Map;

/** 插入阶段只记录实际事件；内部毫秒，报告及控制台统一使用秒。 */
public final class InsertionStatistics {
    public boolean executed;
    public String stopReason = "not_run";
    public long candidatePoolBuilds, candidateTypes, candidateAttempts, areaRejections;
    public long directAttempts, directSuccesses, repackAttempts, repackSuccesses;
    public long repackTimeMs, directTimeMs, elapsedMs, reservedOrdinaryInitialMs;
    public long insertionLimitMs, ordinaryAreaLowerBound, boardsProcessed;

    public Map<String, Object> toReport() {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("executed", executed); result.put("stopReason", stopReason);
        result.put("candidatePoolBuilds", candidatePoolBuilds); result.put("candidateTypes", candidateTypes);
        result.put("candidateAttempts", candidateAttempts); result.put("areaRejections", areaRejections);
        result.put("directAttempts", directAttempts); result.put("directSuccesses", directSuccesses);
        result.put("repackAttempts", repackAttempts); result.put("repackSuccesses", repackSuccesses);
        result.put("boardsProcessed", boardsProcessed); result.put("ordinaryAreaLowerBound", ordinaryAreaLowerBound);
        result.put("directSeconds", directTimeMs / 1000.0); result.put("repackSeconds", repackTimeMs / 1000.0);
        result.put("elapsedSeconds", elapsedMs / 1000.0); result.put("insertionLimitSeconds", insertionLimitMs / 1000.0);
        result.put("reservedOrdinaryInitialSeconds", reservedOrdinaryInitialMs / 1000.0);
        return result;
    }
}
