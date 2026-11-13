package com.foodmate.application.runtime.admission;

import java.util.List;
import java.util.Set;

/** 协调 AgentRun 的短期 Redis 准入租约。 */
public interface AgentAdmissionService {
    Admission admit(String runId, long userId, long sessionId);

    Admission admit(String runId, long userId, long sessionId, int priority);

    List<String> releaseAndPromote(String runId);

    /** 回收过期 Redis 租约，并在没有 release 事件时提升排队 Run。 */
    List<String> promoteQueued();

    /** 返回当前 Redis 准入 active 和 queued 深度，不包含业务标识。 */
    AdmissionSnapshot snapshot();

    void renewActiveLeases();

    /** 按 PostgreSQL 权威 Run 集合续租并清理 Redis 中遗留的 active permit。 */
    default void renewActiveLeases(Set<String> validRunIds) {
        renewActiveLeases();
    }

    void requireCoordination();

    boolean isActive(String runId);

    enum State {
        ACTIVE,
        QUEUED
    }

    record AdmissionSnapshot(int active, int queued) {}

    record Admission(State state, List<String> promotedRunIds) {}
}
