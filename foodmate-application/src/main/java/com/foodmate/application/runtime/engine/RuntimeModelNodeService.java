package com.foodmate.application.runtime.engine;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.foodmate.application.runtime.model.ModelBudgetGuard;
import com.foodmate.application.runtime.port.out.ChatModelPort;
import com.foodmate.application.runtime.port.out.ModelProviderException;
import com.foodmate.application.runtime.service.ModelInvocationService;
import com.foodmate.shared.runtime.V1IntentTask;
import com.foodmate.shared.runtime.V1RunCommand;
import com.foodmate.shared.runtime.V1ToolResult;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/** 受预算约束的模型节点；模型只能返回经过现有 Runtime 契约校验的候选结果。 */
public final class RuntimeModelNodeService {
    private static final Duration DEFAULT_REQUEST_TIMEOUT = Duration.ofSeconds(15);
    private static final BigDecimal DETERMINISTIC_TEMPERATURE = BigDecimal.ZERO;
    private static final String MODEL_TIMEOUT = "MODEL_TIMEOUT";

    private final ModelInvocationService models;
    private final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();

    public RuntimeModelNodeService(ModelInvocationService models) {
        if (models == null) throw new IllegalArgumentException("models is null");
        this.models = models;
    }

    /** 让模型提出任务计划；无效结果回退到已经过确定性校验的计划。 */
    public ModelResult<List<V1IntentTask>> plan(
            V1RunCommand command,
            List<V1IntentTask> deterministicPlan,
            ModelBudgetGuard.Totals totals) {
        String fallback = json(deterministicPlan);
        String prompt =
                "[runtime-planner-v1]\n"
                        + "只返回 JSON 对象 {\"tasks\":[...]}，任务必须使用给定计划的字段和固定 intent。"
                        + "不得增加工具权限、不得修改授权字段。\n"
                        + "用户请求："
                        + command.message().content()
                        + "\n确定性候选计划："
                        + fallback;
        ModelInvocationService.ChatInvocation invocation =
                invoke("planner", command, prompt, 2048, totals);
        List<V1IntentTask> parsed = parsePlan(invocation.response().content());
        if (parsed == null) return new ModelResult<>(deterministicPlan, invocation, false);
        return new ModelResult<>(parsed, invocation, true);
    }

    /** 让模型生成答案文本；无效结果回退到已有 Composer 答案。 */
    public ModelResult<String> compose(
            V1RunCommand command,
            String deterministicAnswer,
            List<V1ToolResult> results,
            ModelBudgetGuard.Totals totals) {
        String prompt =
                "[runtime-composer-v1]\n"
                        + "只返回 JSON 对象 {\"answer\":\"...\"}，答案只能依据工具结果，不得输出密钥、原始授权上下文或 SQL。\n"
                        + "确定性答案："
                        + deterministicAnswer
                        + "\n工具结果摘要："
                        + resultSummary(results);
        ModelInvocationService.ChatInvocation invocation =
                invoke("composer", command, prompt, 1024, totals);
        String parsed = parseAnswer(invocation.response().content());
        return new ModelResult<>(
                parsed == null ? deterministicAnswer : parsed, invocation, parsed != null);
    }

    /** 让模型评估结果质量；无效结果回退到确定性评估。 */
    public ModelResult<EvalDecision> evaluate(
            V1RunCommand command, boolean deterministicSuccess, ModelBudgetGuard.Totals totals) {
        String prompt =
                "[runtime-eval-v1]\n"
                        + "只返回 JSON 对象 {\"eval_result\":\"pass|degrade\",\"eval_reason\":\"...\"}。\n"
                        + "确定性评估："
                        + (deterministicSuccess ? "pass" : "degrade");
        ModelInvocationService.ChatInvocation invocation =
                invoke("eval", command, prompt, 512, totals);
        EvalDecision parsed = parseEval(invocation.response().content());
        EvalDecision fallback =
                new EvalDecision(
                        deterministicSuccess ? "pass" : "degrade",
                        deterministicSuccess ? "TOOL_RESULT_VALID" : "TOOL_RESULT_FAILED");
        return new ModelResult<>(parsed == null ? fallback : parsed, invocation, parsed != null);
    }

    private ModelInvocationService.ChatInvocation invoke(
            String scene,
            V1RunCommand command,
            String prompt,
            int maxOutputTokens,
            ModelBudgetGuard.Totals totals) {
        NodeBudget budget = nodeBudget(command);
        ChatModelPort.ChatRequest request =
                new ChatModelPort.ChatRequest(
                        scene,
                        "route",
                        "runtime",
                        prompt,
                        maxOutputTokens,
                        DETERMINISTIC_TEMPERATURE,
                        budget.deadlineAt(),
                        budget.timeout(),
                        command.traceId());
        try {
            ModelInvocationService.ChatInvocation invocation =
                    models.completeChat("agent_run", scene, request, totals);
            if (!Instant.now().isBefore(budget.deadlineAt()))
                throw new NodeInvocationException(
                        scene,
                        timeoutCode(budget),
                        budget.startedAt(),
                        Instant.now(),
                        false,
                        timeoutAttempts(invocation));
            return invocation;
        } catch (NodeInvocationException exception) {
            throw exception;
        } catch (ModelProviderException exception) {
            throw new NodeInvocationException(
                    scene,
                    timeoutCode(budget, exception),
                    budget.startedAt(),
                    Instant.now(),
                    exception.retryable(),
                    exception.attempts());
        }
    }

    private NodeBudget nodeBudget(V1RunCommand command) {
        Instant startedAt = Instant.now();
        int seconds = command.runtimeOptions().budgetSnapshot().nodeTimeoutSeconds();
        if (seconds <= 0)
            throw new NodeInvocationException(
                    "unknown", "RUNTIME_CONTRACT_INVALID", startedAt, startedAt, false, List.of());
        Instant deadlineAt = command.deadlineAt();
        boolean modelBound = false;
        Instant nodeDeadline = startedAt.plusSeconds(seconds);
        if (nodeDeadline.isBefore(deadlineAt)) {
            deadlineAt = nodeDeadline;
            modelBound = true;
        }
        Instant modelDeadline = startedAt.plus(modelTimeout(command));
        if (modelDeadline.isBefore(deadlineAt)) {
            deadlineAt = modelDeadline;
            modelBound = true;
        }
        Duration remaining = Duration.between(startedAt, deadlineAt);
        if (remaining.isZero() || remaining.isNegative())
            throw new NodeInvocationException(
                    "unknown", "RUNTIME_DEADLINE_EXCEEDED", startedAt, startedAt, false, List.of());
        return new NodeBudget(startedAt, deadlineAt, remaining, modelBound);
    }

    private Duration modelTimeout(V1RunCommand command) {
        V1RunCommand.ModelSnapshot snapshot = command.runtimeOptions().modelSnapshot();
        long timeoutMs =
                snapshot == null ? DEFAULT_REQUEST_TIMEOUT.toMillis() : snapshot.modelTimeoutMs();
        if (timeoutMs <= 0)
            throw new NodeInvocationException(
                    "unknown",
                    "RUNTIME_CONTRACT_INVALID",
                    Instant.now(),
                    Instant.now(),
                    false,
                    List.of());
        return Duration.ofMillis(timeoutMs);
    }

    private String timeoutCode(NodeBudget budget) {
        return budget.modelBound() ? MODEL_TIMEOUT : "RUNTIME_DEADLINE_EXCEEDED";
    }

    private String timeoutCode(NodeBudget budget, ModelProviderException exception) {
        if (budget.modelBound() && !Instant.now().isBefore(budget.deadlineAt()))
            return MODEL_TIMEOUT;
        if (budget.modelBound() && "RUNTIME_DEADLINE_EXCEEDED".equals(exception.code()))
            return MODEL_TIMEOUT;
        if (MODEL_TIMEOUT.equals(exception.code())
                || (!exception.attempts().isEmpty()
                        && exception.attempts().stream()
                                .allMatch(attempt -> "timeout".equals(attempt.status()))))
            return MODEL_TIMEOUT;
        return exception.code();
    }

    private List<ModelProviderException.ProviderAttempt> timeoutAttempts(
            ModelInvocationService.ChatInvocation invocation) {
        return invocation.attempts().stream()
                .map(
                        attempt ->
                                new ModelProviderException.ProviderAttempt(
                                        attempt.providerCode(),
                                        attempt.modelName(),
                                        "timeout",
                                        attempt.usage(),
                                        attempt.costCny(),
                                        attempt.latencyMs(),
                                        attempt.providerRequestId(),
                                        MODEL_TIMEOUT))
                .toList();
    }

    private List<V1IntentTask> parsePlan(String content) {
        try {
            JsonNode root = mapper.readTree(normalize(content));
            JsonNode rawTasks = root.isArray() ? root : root.path("tasks");
            if (!rawTasks.isArray()) return null;
            ObjectMapper reader =
                    mapper.copy()
                            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
            List<V1IntentTask> result = new ArrayList<>();
            for (JsonNode rawTask : rawTasks)
                result.add(reader.treeToValue(rawTask, V1IntentTask.class));
            V1IntentTask.validatePlan(result);
            return List.copyOf(result);
        } catch (JsonProcessingException | IllegalArgumentException exception) {
            return null;
        }
    }

    private String parseAnswer(String content) {
        try {
            String answer = mapper.readTree(normalize(content)).path("answer").asText("").trim();
            if (answer.isBlank() || answer.length() > 10_000) return null;
            return answer;
        } catch (JsonProcessingException exception) {
            return null;
        }
    }

    private EvalDecision parseEval(String content) {
        try {
            JsonNode root = mapper.readTree(normalize(content));
            String result = root.path("eval_result").asText("");
            String reason = root.path("eval_reason").asText("").trim();
            if (!List.of("pass", "degrade").contains(result) || reason.isBlank()) return null;
            return new EvalDecision(
                    result, reason.length() > 256 ? reason.substring(0, 256) : reason);
        } catch (JsonProcessingException exception) {
            return null;
        }
    }

    private String resultSummary(List<V1ToolResult> results) {
        List<String> values =
                results.stream()
                        .map(result -> result.toolName() + ":" + result.status())
                        .limit(20)
                        .toList();
        return values.toString();
    }

    private String normalize(String content) {
        String value = content == null ? "" : content.trim();
        if (value.startsWith("```")) {
            int firstLine = value.indexOf('\n');
            int end = value.lastIndexOf("```");
            if (firstLine >= 0 && end > firstLine)
                value = value.substring(firstLine + 1, end).trim();
        }
        return value;
    }

    private String json(Object value) {
        try {
            return mapper.writeValueAsString(value);
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException(
                    "runtime model fallback cannot be serialized", exception);
        }
    }

    public record ModelResult<T>(
            T value, ModelInvocationService.ChatInvocation invocation, boolean applied) {}

    public record EvalDecision(String result, String reason) {}

    private record NodeBudget(
            Instant startedAt, Instant deadlineAt, Duration timeout, boolean modelBound) {}

    /** 模型节点失败的脱敏事实，交由 Runtime 状态机按序写入失败事件。 */
    public static final class NodeInvocationException extends RuntimeException {
        private final String node;
        private final String code;
        private final Instant startedAt;
        private final Instant finishedAt;
        private final boolean retryable;
        private final List<ModelProviderException.ProviderAttempt> attempts;

        public NodeInvocationException(
                String node,
                String code,
                Instant startedAt,
                Instant finishedAt,
                boolean retryable,
                List<ModelProviderException.ProviderAttempt> attempts) {
            super("runtime model node failed: " + code);
            this.node = node;
            this.code = code;
            this.startedAt = startedAt;
            this.finishedAt = finishedAt;
            this.retryable = retryable;
            this.attempts = attempts == null ? List.of() : List.copyOf(attempts);
        }

        public String node() {
            return node;
        }

        public String code() {
            return code;
        }

        public Instant startedAt() {
            return startedAt;
        }

        public Instant finishedAt() {
            return finishedAt;
        }

        public boolean retryable() {
            return retryable;
        }

        public List<ModelProviderException.ProviderAttempt> attempts() {
            return attempts;
        }
    }
}
