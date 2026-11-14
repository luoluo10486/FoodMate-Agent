package com.foodmate.application.common.service;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

/** 记录低基数 Agent 操作指标，业务标识不会进入指标标签。 */
@Service
public class AgentOperationMetrics {
    private static final Set<String> TRANSPORTS = Set.of("http", "rocketmq", "local");
    private static final Set<String> EVAL_RESULTS = Set.of("pass", "degrade", "failed");
    private static final Set<String> OPERATIONS =
            Set.of(
                    "dispatch",
                    "proposal",
                    "result",
                    "event",
                    "admission",
                    "recovery",
                    "sse_replay",
                    "knowledge_index",
                    "visibility",
                    "purge");
    private static final Set<String> RESULTS =
            Set.of(
                    "success",
                    "failed",
                    "duplicate",
                    "redelivered",
                    "rejected",
                    "accepted",
                    "retry",
                    "terminal",
                    "pending",
                    "leased");
    private static final Set<String> REASONS =
            Set.of(
                    "published",
                    "delivered",
                    "relay_error",
                    "inbox",
                    "consumer_error",
                    "last_event_id",
                    "accepted",
                    "routed",
                    "model_usage",
                    "context_assembled",
                    "tool_proposal",
                    "tool_result",
                    "eval_decided",
                    "answer_stream",
                    "completed",
                    "failed",
                    "cancelled",
                    "checkpoint_saved",
                    "received",
                    "http",
                    "rocketmq",
                    "leased",
                    "retry",
                    "redelivery",
                    "duplicate",
                    "replay",
                    "knowledge_index",
                    "visibility",
                    "purge",
                    "database",
                    "object_storage",
                    "vector_index",
                    "relay",
                    "queue_depth",
                    "candidate",
                    "recovered",
                    "recovery_error");
    private final MeterRegistry registry;
    private final Map<String, AtomicLong> queueDepths = new ConcurrentHashMap<>();

    public AgentOperationMetrics(ObjectProvider<MeterRegistry> registryProvider) {
        this.registry = registryProvider.getIfAvailable();
    }

    public void count(String transport, String operation, String result, String reason) {
        if (registry == null) return;
        Counter.builder("foodmate.agent.operations")
                .description("Agent dispatch, proposal, result, event and replay outcomes")
                .tags(
                        "transport", tag(transport, TRANSPORTS),
                        "operation", tag(operation, OPERATIONS),
                        "result", tag(result, RESULTS),
                        "reason", tag(reason, REASONS))
                .register(registry)
                .increment();
    }

    /** 记录 Eval 结果及模型失败的低基数质量指标。 */
    public void evalOutcome(String result, String reason, long latencyMs) {
        if (registry == null) return;
        String normalizedResult = tag(result, EVAL_RESULTS);
        String normalizedReason = evalReason(reason);
        Counter.builder("foodmate.agent.eval.outcomes")
                .description("Eval decisions and model quality gate failures")
                .tags("result", normalizedResult, "reason", normalizedReason)
                .register(registry)
                .increment();
        Timer.builder("foodmate.agent.eval.latency")
                .description("Eval decision latency")
                .tags("result", normalizedResult, "reason", normalizedReason)
                .publishPercentiles(0.50, 0.95, 0.99)
                .register(registry)
                .record(Math.max(0, latencyMs), TimeUnit.MILLISECONDS);
    }

    /** 记录结构化用户反馈的低基数质量指标。 */
    public void feedbackOutcome(boolean helpful, boolean highRisk) {
        if (registry == null) return;
        Counter.builder("foodmate.agent.eval.feedback")
                .description("Structured user feedback for Eval quality")
                .tags(
                        "result", helpful ? "helpful" : "unhelpful",
                        "risk", highRisk ? "high" : "normal")
                .register(registry)
                .increment();
    }

    public void latency(
            String transport, String operation, String result, String reason, long millis) {
        if (registry == null) return;
        Timer.builder("foodmate.agent.terminal.latency")
                .description("Request to Agent terminal state latency")
                .tags(
                        "transport", tag(transport, TRANSPORTS),
                        "operation", tag(operation, OPERATIONS),
                        "result", tag(result, RESULTS),
                        "reason", tag(reason, REASONS))
                .publishPercentiles(0.50, 0.95, 0.99)
                .register(registry)
                .record(Math.max(0, millis), java.util.concurrent.TimeUnit.MILLISECONDS);
    }

    public void queueDepth(String transport, String operation, long value) {
        if (registry == null) return;
        queueDepth(transport, operation, "pending", value);
    }

    /** 记录固定队列状态的当前深度，不把动态业务标识加入标签。 */
    public void queueDepth(String transport, String operation, String state, long value) {
        if (registry == null) return;
        String normalizedTransport = tag(transport, TRANSPORTS);
        String normalizedOperation = tag(operation, OPERATIONS);
        String normalizedResult = tag(state, RESULTS);
        String normalizedReason = tag("queue_depth", REASONS);
        String key =
                normalizedTransport
                        + ":"
                        + normalizedOperation
                        + ":"
                        + normalizedResult
                        + ":"
                        + normalizedReason;
        AtomicLong depth =
                queueDepths.computeIfAbsent(
                        key,
                        ignored -> {
                            AtomicLong gaugeValue = new AtomicLong();
                            registry.gauge(
                                    "foodmate.agent.queue.depth",
                                    java.util.List.of(
                                            io.micrometer.core.instrument.Tag.of(
                                                    "transport", normalizedTransport),
                                            io.micrometer.core.instrument.Tag.of(
                                                    "operation", normalizedOperation),
                                            io.micrometer.core.instrument.Tag.of(
                                                    "result", normalizedResult),
                                            io.micrometer.core.instrument.Tag.of(
                                                    "reason", normalizedReason)),
                                    gaugeValue);
                            return gaugeValue;
                        });
        depth.set(Math.max(0, value));
    }

    public Timer.Sample start() {
        return registry == null ? null : Timer.start(registry);
    }

    public void stop(
            Timer.Sample sample, String transport, String operation, String result, String reason) {
        if (sample == null || registry == null) return;
        sample.stop(
                Timer.builder("foodmate.agent.request.latency")
                        .tags(
                                "transport", tag(transport, TRANSPORTS),
                                "operation", tag(operation, OPERATIONS),
                                "result", tag(result, RESULTS),
                                "reason", tag(reason, REASONS))
                        .publishPercentiles(0.50, 0.95, 0.99)
                        .register(registry));
    }

    private static String tag(String value, Set<String> allowed) {
        if (value == null || value.isBlank()) return "unknown";
        String normalized = value.trim().toLowerCase();
        return allowed.contains(normalized) ? normalized : "other";
    }

    private static String evalReason(String reason) {
        String normalized = reason == null ? "" : reason.trim().toUpperCase();
        if (normalized.contains("SCHEMA")) return "schema_invalid";
        if (normalized.contains("PROVIDER")) return "provider_failure";
        if (normalized.contains("TIMEOUT")) return "timeout";
        if (normalized.contains("BUDGET")) return "budget_exceeded";
        if ("TOOL_RESULT_VALID".equals(normalized)) return "tool_result_valid";
        if ("TOOL_RESULT_FAILED".equals(normalized)) return "tool_result_failed";
        return "other";
    }
}
