"""M1-4 的确定性 Agent 内核。

本模块先提供可替换的执行边界：模型、Java 记忆写入和 Tool/SQL 仍由后续适配器接入，
但 Router、Planner、预算、上下文、Eval 和回答分片已经有稳定且可测试的行为。
"""

from __future__ import annotations

import hashlib
import json
import math
import os
import re
import time
from dataclasses import asdict, dataclass, field
from datetime import datetime, timezone
from typing import Any, Callable

from model_provider import ModelProviderError, ModelRequest, ModelRouter, ProviderAttempt
from intent_classifier import (
    CLASSIFIER_VERSION,
    MAX_CONTEXT_MESSAGE_CHARS,
    MAX_CONTEXT_MESSAGES,
    IntentClassificationError,
    classify_intent,
)
from proposal_protocol import Proposal, validate_proposal
from prompt_templates import render_prompt
from sql_planner import SqlPlan, SqlPlannerError, planner_from_environment


def _digest(value: Any) -> str:
    raw = json.dumps(value, ensure_ascii=False, sort_keys=True, separators=(",", ":"), default=str)
    return "sha256:" + hashlib.sha256(raw.encode("utf-8")).hexdigest()


@dataclass(frozen=True)
class BudgetSnapshot:
    max_total_tokens: int = 30000
    max_cost_cny: float = 0.50
    max_total_steps: int = 30
    max_model_calls: int = 12
    max_replans: int = 1
    max_answer_rewrites: int = 1
    revision: int = 1
    config_version: str = "m1-4-default"

    @classmethod
    def from_command(cls, command: dict[str, Any]) -> "BudgetSnapshot":
        raw = command.get("budget_snapshot") or command.get("runtime_options", {}).get("budget_snapshot") or {}
        values = {
            key: raw[key] for key in (
                "max_total_tokens", "max_cost_cny", "max_total_steps", "max_model_calls",
                "max_replans", "max_answer_rewrites", "revision", "config_version",
            ) if key in raw
        }
        return cls(**values)


@dataclass
class Usage:
    tokens: int = 0
    cost_cny: float = 0.0
    model_calls: int = 0
    steps: int = 0

    def ratio(self, budget: BudgetSnapshot) -> float:
        token_ratio = self.tokens / budget.max_total_tokens
        cost_ratio = self.cost_cny / budget.max_cost_cny
        return max(token_ratio, cost_ratio)


@dataclass(frozen=True)
class BudgetPolicy:
    mode: str
    allow_reflection: bool
    allow_optional_retrieval: bool
    allow_replan: bool
    allow_answer_rewrite: bool
    allow_new_model_call: bool
    requires_confirmation: bool

    def as_dict(self) -> dict[str, object]:
        return {
            "mode": self.mode,
            "allow_reflection": self.allow_reflection,
            "allow_optional_retrieval": self.allow_optional_retrieval,
            "allow_replan": self.allow_replan,
            "allow_answer_rewrite": self.allow_answer_rewrite,
            "allow_new_model_call": self.allow_new_model_call,
            "requires_confirmation": self.requires_confirmation,
        }


@dataclass(frozen=True)
class RouteDecision:
    intent: str
    complexity: str
    risk_level: str
    missing_slots: tuple[str, ...] = ()
    confidence: float | None = None
    reason_code: str = "UNSPECIFIED"
    classifier_version: str = "unknown"
    entities: dict[str, str | None] = field(default_factory=dict)
    clarification_question: str | None = None
    intent_candidates: tuple[str, ...] = ()
    # Structured sub-intents retained for multi-intent routing.
    intent_tasks: tuple[dict[str, Any], ...] = ()


@dataclass(frozen=True)
class Plan:
    steps: tuple[str, ...]
    route: RouteDecision
    plan_version: str = "m1-4-deterministic-plan-v1"
    intent_tasks: tuple[dict[str, Any], ...] = ()


WORKFLOW_EDGES: dict[str, frozenset[str]] = {
    "start": frozenset({"router"}),
    "router": frozenset({"planner", "composer", "terminal"}),
    "planner": frozenset({"clarification", "execution", "composer", "terminal"}),
    "clarification": frozenset({"composer", "terminal"}),
    "execution": frozenset({"validator", "terminal"}),
    "validator": frozenset({"composer", "planner", "terminal"}),
    "composer": frozenset({"eval", "terminal"}),
    "eval": frozenset({"terminal"}),
    "terminal": frozenset(),
}


class WorkflowGraph:
    """M1-4 白名单状态图；节点只能沿固定边推进，不能由模型动态加边。"""

    def __init__(self, max_steps: int):
        self.max_steps = max_steps
        self.current = "start"
        self.nodes: list[str] = []
        self.transitions: list[dict[str, str]] = []
        self.terminal_reason: str | None = None

    def enter(self, node: str) -> bool:
        if node not in WORKFLOW_EDGES.get(self.current, ()):
            raise RuntimeError("WORKFLOW_EDGE_NOT_ALLOWED")
        if len(self.nodes) >= self.max_steps:
            self.terminal_reason = "MAX_TOTAL_STEPS"
            self.current = "terminal"
            if not self.nodes or self.nodes[-1] != "terminal":
                self.nodes.append("terminal")
            return False
        previous = self.current
        self.current = node
        self.nodes.append(node)
        self.transitions.append({"from": previous, "to": node})
        return True

    def as_dict(self) -> dict[str, object]:
        return {
            "nodes": list(self.nodes),
            "transitions": list(self.transitions),
            "terminal_reason": self.terminal_reason,
        }


@dataclass(frozen=True)
class Context:
    messages: tuple[dict[str, Any], ...]
    summary: dict[str, Any] | None
    memories: tuple[dict[str, Any], ...]
    unresolved_slots: tuple[str, ...]
    sources: dict[str, tuple[str, ...]]
    estimated_tokens: int = 0
    tool_results: tuple[dict[str, Any], ...] = ()
    analysis_plan: dict[str, Any] | None = None
    citations: tuple[dict[str, Any], ...] = ()


class ContextBuilder:
    """按固定优先级组装上下文；Python 只读取 Java 已授权的上下文。"""

    ALLOWED_MEMORY_TYPES = frozenset(
        {
            "preference",
            "constraint",
            "routine",
            "cooking_skill",
            "budget_habit",
            "time_habit",
            "interaction_preference",
            "user_rule",
        }
    )
    INTENT_MEMORY_TYPES = {
        "planning": ALLOWED_MEMORY_TYPES,
        "cooking": frozenset(
            {
                "preference",
                "constraint",
                "routine",
                "cooking_skill",
                "interaction_preference",
                "user_rule",
            }
        ),
        "record": frozenset(
            {"preference", "constraint", "routine", "budget_habit", "user_rule"}
        ),
        "nutrition": frozenset(
            {"preference", "constraint", "budget_habit", "user_rule"}
        ),
        "analysis": frozenset(
            {"preference", "constraint", "budget_habit", "user_rule"}
        ),
    }

    def __init__(
        self,
        max_recent_messages: int = 8,
        max_context_tokens: int = 12000,
        now_provider: Any = None,
    ):
        self.max_recent_messages = max_recent_messages
        self.max_context_tokens = max_context_tokens
        self._now_provider = now_provider or (lambda: datetime.now(timezone.utc))

    @staticmethod
    def _estimate_tokens(messages: tuple[dict[str, Any], ...], summary: dict[str, Any] | None, memories: tuple[dict[str, Any], ...], tool_results: tuple[dict[str, Any], ...] = ()) -> int:
        # 这是预算上界估算，不冒充供应商 tokenizer；真实 usage 仍以 provider 返回为准。
        raw = json.dumps({"messages": messages, "summary": summary, "memories": memories, "tool_results": tool_results}, ensure_ascii=False, separators=(",", ":"), default=str)
        return max(1, len(raw))

    def _authorized_memories(self, raw_memories: Any, route: Any) -> tuple[dict[str, Any], ...]:
        """再次收窄 Java 授权范围，避免 Runtime 直接接受越权记忆类型。"""
        intent = str(getattr(route, "intent", "general"))
        allowed_types = self.INTENT_MEMORY_TYPES.get(intent, self.ALLOWED_MEMORY_TYPES)
        result: list[dict[str, Any]] = []
        seen_keys: set[tuple[str, str]] = set()
        for item in raw_memories or ():
            if not isinstance(item, dict):
                continue
            memory_id = str(item.get("memory_id") or "").strip()
            memory_type = str(item.get("memory_type") or "").strip().lower()
            memory_key = str(item.get("memory_key") or "").strip()
            # 兼容只携带 memory_id 的旧回放事件；真实 Java 授权上下文必须带类型。
            if not memory_id or (memory_type and memory_type not in allowed_types):
                continue
            if self._memory_is_deleted(item) or not self._memory_is_current(item):
                continue
            if item.get("confirmation_status") not in (None, "confirmed"):
                continue
            dedup_key = (memory_type, memory_key or memory_id)
            if dedup_key in seen_keys:
                continue
            seen_keys.add(dedup_key)
            result.append(dict(item))
            if len(result) >= 8:
                break
        return tuple(result)

    @staticmethod
    def _memory_is_deleted(item: dict[str, Any]) -> bool:
        """删除标记只接受明确的真值，避免字符串 false 被 Python 当作真值。"""
        value = item.get("is_deleted")
        if isinstance(value, bool):
            return value
        if value is None:
            return False
        return str(value).strip().lower() in {"true", "1", "yes"}

    def _memory_is_current(self, item: dict[str, Any]) -> bool:
        """过期时间无法安全解析时拒绝注入，防止旧事实绕过 Java 过滤。"""
        expires_at = item.get("expires_at")
        if expires_at in (None, ""):
            return True
        if isinstance(expires_at, datetime):
            parsed = expires_at
        elif isinstance(expires_at, str):
            try:
                parsed = datetime.fromisoformat(expires_at.replace("Z", "+00:00"))
            except ValueError:
                return False
        else:
            return False
        if parsed.tzinfo is None:
            return False
        return parsed.astimezone(timezone.utc) > self._now_provider().astimezone(timezone.utc)

    def build(self, command: dict[str, Any], route: RouteDecision) -> Context:
        authorized = command.get("authorized_context") or {}
        raw_messages = list(authorized.get("recent_messages") or [])
        current = command.get("message") or {}
        if current and not any(str(item.get("message_id")) == str(current.get("message_id")) for item in raw_messages):
            raw_messages.append(current)
        messages = list(raw_messages[-self.max_recent_messages:])
        summary = authorized.get("session_summary")
        summary = summary if isinstance(summary, dict) else None
        memories = self._authorized_memories(authorized.get("long_term_memories"), route)
        tool_results = tuple(authorized.get("tool_results") or ())
        analysis_plan = authorized.get("database_query_plan")
        if not isinstance(analysis_plan, dict):
            analysis_plan = next(
                (
                    item.get("query_plan")
                    for item in reversed(tool_results)
                    if isinstance(item.get("query_plan"), dict)
                ),
                None,
            )
        citations = tuple(authorized.get("citations") or ())
        # 先保留最新消息，再从最旧的原始消息开始裁剪；当前输入在最后，不会被裁掉。
        while len(messages) > 1 and self._estimate_tokens(tuple(messages), summary, memories, tool_results) > self.max_context_tokens:
            messages.pop(0)
        messages = tuple(messages)
        unresolved = tuple(route.missing_slots)
        sources = {
            "message_id": tuple(str(item["message_id"]) for item in messages if item.get("message_id") is not None),
            "summary_id": ((str(summary["summary_id"]),) if summary and summary.get("summary_id") is not None else ()),
            "memory_id": tuple(str(item["memory_id"]) for item in memories if item.get("memory_id") is not None),
            "citation_id": tuple(str(item["citation_id"]) for item in authorized.get("citations") or () if item.get("citation_id") is not None),
            "invocation_id": tuple(str(item["invocation_id"]) for item in tool_results if item.get("invocation_id") is not None),
        }
        return Context(
            messages,
            summary,
            memories,
            unresolved,
            sources,
            self._estimate_tokens(messages, summary, memories, tool_results)
            + len(json.dumps(citations, ensure_ascii=False)),
            tool_results,
            analysis_plan if isinstance(analysis_plan, dict) else None,
            citations,
        )


class DeterministicRouter:
    """Explicit offline/test route; production classification uses the shared LLM route."""

    def route(self, content: str) -> RouteDecision:
        text = content.strip()
        lower = text.lower()
        risk = _risk_level(text)
        if re.fullmatch(r"[0-9\s.+\-*/%()]+", text) or (
            "计算" in text and any(character.isdigit() for character in text)
        ):
            return RouteDecision("calculation", "complex", risk)
        # 读取计划、清单或完成度属于 SQL Agent；只有生成、保存才进入写入规划。
        if any(word in text for word in ("完成度", "缺项", "出现次数", "出现了几次", "吃了几次", "吃过几次")):
            return RouteDecision("analysis", "complex", risk)
        if any(word in text for word in ("查看", "查询", "列出", "获取")) and any(
            word in text for word in ("计划", "购物清单", "采购清单")
        ):
            return RouteDecision("analysis", "complex", risk)
        # 计划请求经常包含早餐、午餐和晚餐；明确的写入意图优先于约束中的“蛋白质”等分析词。
        if any(word in text for word in ("计划", "食谱", "购物清单")) and not any(
            word in text for word in ("分析", "查看", "查询", "统计")
        ):
            return RouteDecision("planning", "complex", risk, ("days",) if "天" not in text else ())
        # Analysis questions often describe the absence of records. Match the
        # requested operation before the noun "记录" so those questions do not
        # enter the write-oriented route.
        if any(word in text for word in ("分析", "营养", "蛋白质", "热量")):
            return RouteDecision("analysis", "complex", risk)
        if any(word in text for word in ("记录", "吃了", "早餐", "午餐", "晚餐")):
            return RouteDecision("record", "complex" if len(text) > 60 else "simple", risk)
        return RouteDecision("knowledge_qna", "simple", risk)


def classify_route(
    command: dict[str, Any], model_router: ModelRouter | None = None
) -> tuple[RouteDecision, list[ProviderAttempt]]:
    """Classify the outer workflow with the LLM; failures stop at clarification."""
    content = str((command.get("message") or {}).get("content", "")).strip()
    risk = _risk_level(content)
    mode = os.getenv("FOODMATE_AGENT_INTENT_CLASSIFIER_MODE", "llm").strip().lower()
    if mode == "stub":
        route = DeterministicRouter().route(content)
        task = {
            "task_id": "task-1",
            "source_order": 1,
            "task_text": content or "当前任务",
            "intent": route.intent,
            "confidence": None,
            "entities": {},
            "missing_slots": list(route.missing_slots),
            "risk_level": route.risk_level,
            "depends_on": [],
        }
        return (
            RouteDecision(
                route.intent,
                route.complexity,
                route.risk_level,
                route.missing_slots,
                None,
                "LOCAL_RULE_STUB",
                "deterministic-stub-v1",
                {},
                None,
                (route.intent,),
                (task,),
            ),
            [],
        )
    if mode != "llm":
        return _classification_clarification(risk, "INTENT_CLASSIFIER_MODE_INVALID"), []

    options = command.get("runtime_options") or {}
    budget = BudgetSnapshot.from_command(command)
    if budget.max_model_calls <= 0:
        return _classification_clarification(risk, "INTENT_CLASSIFIER_BUDGET_EXHAUSTED"), []
    try:
        result, attempts = classify_intent(
            content,
            _intent_context(command),
            model_router or ModelRouter(),
            governed_route=options.get("model_snapshot")
            if isinstance(options.get("model_snapshot"), dict)
            else None,
            deadline_at=command.get("deadline_at"),
        )
    except ModelProviderError as error:
        return _classification_clarification(risk, error.code), list(error.attempts)
    except IntentClassificationError as error:
        return _classification_clarification(risk, error.code), list(error.attempts)

    if result.status == "needs_clarification":
        candidate_names = tuple(item["name"] for item in result.intents)
        intent_tasks = tuple(
            _route_intent_task(item, content, index)
            for index, item in enumerate(result.intents, start=1)
        )
        missing_slots = result.missing_slots
        clarification_question = result.clarification_question
        reason_code = result.reason_code
        if len(intent_tasks) > 1:
            missing_slots = ("intent",)
            clarification_question = clarification_question or (
                "你希望我先处理哪些事项：" + "、".join(candidate_names) + "？"
            )
            reason_code = "MULTIPLE_INTENTS"
        return (
            RouteDecision(
                candidate_names[0] if len(candidate_names) == 1 else "clarification",
                "simple",
                risk,
                missing_slots,
                max((item["confidence"] for item in result.intents), default=None),
                reason_code,
                result.classifier_version,
                result.intents[0]["entities"] if result.intents else {},
                clarification_question,
                candidate_names,
                intent_tasks,
            ),
            attempts,
        )

    if len(result.intents) > 1:
        candidate_names = tuple(item["name"] for item in result.intents)
        intent_tasks = tuple(
            _route_intent_task(item, content, index)
            for index, item in enumerate(result.intents, start=1)
        )
        return (
            RouteDecision(
                candidate_names[0],
                "complex",
                risk,
                result.missing_slots,
                max((item["confidence"] for item in result.intents), default=None),
                "MULTIPLE_INTENTS",
                result.classifier_version,
                result.intents[0]["entities"],
                result.clarification_question,
                candidate_names,
                intent_tasks,
            ),
            attempts,
        )

    classified = result.intents[0]
    intent = classified["name"]
    complexity = (
        "simple"
        if intent == "knowledge_qna" or (intent == "record" and len(content) <= 60)
        else "complex"
    )
    return (
        RouteDecision(
            intent,
            complexity,
            risk,
            (),
            classified["confidence"],
            result.reason_code,
            result.classifier_version,
            classified["entities"],
            None,
            (intent,),
            (
                {
                    "task_id": "task-1",
                    "source_order": 1,
                    "task_text": content,
                    "intent": intent,
                    "confidence": classified["confidence"],
                    "entities": dict(classified["entities"]),
                    "missing_slots": list(classified.get("missing_slots", ())),
                    "risk_level": _merge_risk_level(risk, classified.get("risk_level")),
                    "depends_on": list(classified.get("depends_on", ())),
                },
            ),
        ),
        attempts,
    )


def _route_intent_task(item: dict[str, Any], content: str, fallback_order: int) -> dict[str, Any]:
    """将模型任务转换为运行时任务，并重新应用确定性的安全风险规则。"""
    return {
        "task_id": str(item.get("task_id") or f"task-{fallback_order}"),
        "source_order": int(item.get("source_order") or fallback_order),
        "task_text": str(item.get("task_text") or content).strip(),
        "intent": item["name"],
        "confidence": item["confidence"],
        "entities": dict(item["entities"]),
        "missing_slots": list(item.get("missing_slots", ())),
        "risk_level": _merge_risk_level(_risk_level(content), item.get("risk_level")),
        "depends_on": list(item.get("depends_on", ())),
    }


def _merge_risk_level(content_risk: str, classified_risk: Any) -> str:
    """模型不能降低确定性高风险判定，只能被安全规则提升。"""
    if content_risk == "high" or classified_risk == "high":
        return "high"
    return "low"


def _risk_level(content: str) -> str:
    # High-risk wording remains a deterministic safety signal, separate from intent selection.
    sensitive_topics = (
        "疾病", "诊断", "处方", "过敏", "孕期", "孕妇", "备孕", "哺乳", "婴幼儿",
        "儿童", "老人", "糖尿病", "肾病", "慢性病", "肾脏", "血压", "补充剂", "保健品",
        "药物", "酒精", "戒断", "咖啡因", "能量饮料", "食物中毒",
    )
    return "high" if any(word in content for word in sensitive_topics) else "low"


def _classification_clarification(
    risk_level: str, reason_code: str
) -> RouteDecision:
    return RouteDecision(
        "clarification",
        "simple",
        risk_level,
        ("intent",),
        0.0,
        reason_code,
        CLASSIFIER_VERSION,
        {},
        "我暂时无法可靠判断你希望我执行哪类操作，请重新描述你的目标。",
    )


def _intent_context(command: dict[str, Any]) -> list[dict[str, str]]:
    authorized = command.get("authorized_context") or {}
    raw_messages = list(authorized.get("recent_messages") or [])
    current = command.get("message") or {}
    current_id = current.get("message_id")
    if current and (
        current_id is None
        or not any(
            isinstance(item, dict) and str(item.get("message_id")) == str(current_id)
            for item in raw_messages
        )
    ):
        raw_messages.append(current)
    context: list[dict[str, str]] = []
    for item in raw_messages[-MAX_CONTEXT_MESSAGES:]:
        if not isinstance(item, dict):
            continue
        role = str(item.get("role") or "").lower()
        content = str(item.get("content") or "").strip()
        if role not in {"user", "assistant", "human", "ai"} or not content:
            continue
        context.append({"role": role, "content": content[:MAX_CONTEXT_MESSAGE_CHARS]})
    summary = authorized.get("session_summary")
    if isinstance(summary, dict):
        text = str(summary.get("summary") or summary.get("content") or "").strip()
        if text:
            context.insert(0, {"role": "session_summary", "content": text[:MAX_CONTEXT_MESSAGE_CHARS]})
    return context[-MAX_CONTEXT_MESSAGES:]


class DeterministicPlanner:
    def plan(self, route: RouteDecision) -> Plan:
        if len(route.intent_tasks) > 1:
            # 多意图的任务图由 TaskPlan 调度；这里仅保留统一答案汇总节点。
            return Plan(("compose",), route, intent_tasks=route.intent_tasks)
        if route.missing_slots:
            return Plan(("clarify",), route)
        if route.complexity == "simple":
            return Plan(("compose",), route)
        return Plan(("retrieve_authorized_context", "validate_facts", "compose"), route)


@dataclass(frozen=True)
class EvalDecision:
    result: str
    reason: str
    score: float | None = None
    evaluator_version: str = "deterministic-eval-v1"


class LlmEvalGate:
    """解析独立 Judge 的结构化结果；硬规则仍由 DeterministicEvalGate 主导。"""

    def __init__(self, min_score: float | None = None):
        raw = os.getenv("FOODMATE_AGENT_EVAL_MIN_SCORE", "0.75") if min_score is None else min_score
        try:
            self.min_score = float(raw)
        except (TypeError, ValueError):
            self.min_score = math.nan

    def evaluate(self, response: str) -> EvalDecision:
        try:
            value = json.loads(response)
            passed = value["passed"]
            score = float(value["score"])
            reason = str(value.get("reason") or "LLM_JUDGE")
        except (json.JSONDecodeError, KeyError, TypeError, ValueError):
            return EvalDecision("degrade", "EVAL_SCHEMA_INVALID", evaluator_version="llm-judge-v1")
        if not isinstance(passed, bool) or not math.isfinite(score) or not 0 <= score <= 1:
            return EvalDecision("degrade", "EVAL_SCORE_INVALID", evaluator_version="llm-judge-v1")
        if not math.isfinite(self.min_score) or not 0 <= self.min_score <= 1:
            return EvalDecision("degrade", "EVAL_THRESHOLD_INVALID", score=score, evaluator_version="llm-judge-v1")
        if not passed or score < self.min_score:
            return EvalDecision(
                "degrade",
                "EVAL_SCORE_BELOW_THRESHOLD" if passed else "EVAL_JUDGE_REJECTED",
                score=score,
                evaluator_version="llm-judge-v1",
            )
        return EvalDecision("pass", reason, score=score, evaluator_version="llm-judge-v1")


class DeterministicEvalGate:
    """候选正文发布前的硬规则门禁。"""

    def evaluate(self, answer: str, route: RouteDecision, usage: Usage, budget: BudgetSnapshot) -> EvalDecision:
        if not answer.strip():
            return EvalDecision("reject", "ANSWER_EMPTY", score=0.0)
        if usage.ratio(budget) >= 1:
            return EvalDecision("degrade", "BUDGET_EXHAUSTED", score=0.0)
        if route.risk_level == "high":
            return EvalDecision("degrade", "REQUEST_REVIEW_NO_HUMAN_REVIEWER", score=0.0)
        return EvalDecision("pass", "DETERMINISTIC_RULES_PASSED", score=1.0)


class StepValidator:
    """在进入 Composer 前检查步骤白名单、授权来源和必要输出，避免模型绕过状态机。"""

    ALLOWED_STEPS = frozenset({"clarify", "compose", "retrieve_authorized_context", "validate_facts"})

    def validate(self, route: RouteDecision, plan: Plan, context: Context) -> None:
        if not plan.steps or any(step not in self.ALLOWED_STEPS for step in plan.steps):
            raise ValueError("STEP_VALIDATION_FAILED: unknown plan step")
        if plan.route != route:
            raise ValueError("STEP_VALIDATION_FAILED: plan route mismatch")
        if plan.steps == ("clarify",) and not route.missing_slots:
            raise ValueError("STEP_VALIDATION_FAILED: clarification has no missing slot")
        if len(route.intent_tasks) > 1 and route.missing_slots:
            raise ValueError("STEP_VALIDATION_FAILED: multi-intent plan has unresolved slot")
        if len(route.intent_tasks) > 1 and plan.steps != ("compose",):
            raise ValueError("STEP_VALIDATION_FAILED: multi-intent plan must use compose")
        if route.complexity == "complex" and not route.missing_slots and "validate_facts" not in plan.steps:
            raise ValueError("STEP_VALIDATION_FAILED: complex plan lacks fact validation")
        if route.missing_slots and plan.steps != ("clarify",):
            raise ValueError("STEP_VALIDATION_FAILED: clarification plan has side effects")
        if any(any(not item for item in source) for source in context.sources.values() if source is not None):
            raise ValueError("STEP_VALIDATION_FAILED: invalid context source")
        invocation_ids = [item.get("invocation_id") for item in context.tool_results]
        if any(not item for item in invocation_ids) or len(invocation_ids) != len(set(invocation_ids)):
            raise ValueError("STEP_VALIDATION_FAILED: duplicate or missing tool invocation")
        if any(
            item.get("status") not in {"succeeded", "failed", "rejected", "skipped"}
            for item in context.tool_results
        ):
            raise ValueError("STEP_VALIDATION_FAILED: invalid tool result status")
        if set(invocation_ids) - set(context.sources.get("invocation_id", ())):
            raise ValueError("STEP_VALIDATION_FAILED: tool result source mismatch")


@dataclass(frozen=True)
class ReflectionResult:
    accepted: bool
    reason: str


class Reflector:
    """Deterministic post-composition check; it never calls Eval or a model."""

    MAX_ANSWER_CHARS = 12000

    def reflect(
        self, answer: str, route: RouteDecision, context: Context
    ) -> ReflectionResult:
        if not answer or not answer.strip():
            return ReflectionResult(False, "REFLECTION_ANSWER_EMPTY")
        if len(answer) > self.MAX_ANSWER_CHARS:
            return ReflectionResult(False, "REFLECTION_ANSWER_TOO_LONG")
        if (
            route.missing_slots
            and not route.clarification_question
            and not all(slot in answer for slot in route.missing_slots)
        ):
            return ReflectionResult(False, "REFLECTION_CLARIFICATION_MISSING_SLOT")
        if route.complexity == "complex" and not context.messages:
            return ReflectionResult(False, "REFLECTION_NO_AUTHORIZED_SOURCE")
        if any(
            item.get("status") == "succeeded"
            and "rows" not in item
            and not item.get("error_code")
            for item in context.tool_results
        ):
            return ReflectionResult(False, "REFLECTION_TOOL_RESULT_INCOMPLETE")
        return ReflectionResult(True, "REFLECTION_PASSED")


class DeterministicComposer:
    def compose(self, content: str, route: RouteDecision, context: Context, budget_mode: str) -> str:
        if route.missing_slots:
            if route.clarification_question:
                return route.clarification_question
            return "为了继续处理，请补充以下信息：" + "、".join(route.missing_slots) + "。"
        if route.intent == "analysis" and context.tool_results:
            analysis = self._compose_analysis(context, budget_mode)
            if analysis is not None:
                return analysis
        if route.intent == "calculation" and context.tool_results:
            calculation = self._compose_calculation(context, budget_mode)
            if calculation is not None:
                return calculation
        if route.intent == "planning" and context.tool_results:
            validation = self._compose_plan_validation(context, budget_mode)
            if validation is not None:
                return validation
        skipped = [
            str(item.get("tool_name") or "未命名工具")
            for item in context.tool_results
            if item.get("status") == "skipped"
        ]
        if skipped:
            prefix = "节省模式：" if budget_mode in {"economy", "partial"} else ""
            return (
                f"{prefix}本次处理跳过了 {'、'.join(skipped)} 工具步骤，"
                "因此结果可能不完整，未生成需要该步骤才能确认的完整结论。"
            )
        prefix = "节省模式：" if budget_mode in {"economy", "partial"} else ""
        recent = len(context.messages)
        tool_note = ""
        if context.tool_results:
            tool_note = f"已回注 {len(context.tool_results)} 个 Java 工具结果。"
        if route.intent == "knowledge_qna" and context.citations:
            evidence = [
                {
                    "资料": str(item.get("title") or "公共资料"),
                    "章节": str(item.get("section_path") or ""),
                    "片段": str(item.get("snippet") or ""),
                }
                for item in context.citations
                if item.get("snippet")
            ]
            if evidence:
                return (
                    "请根据用户问题作答。以下是公共知识库检索证据，"
                    "只在片段支持时引用其内容；证据不足时明确说明。\n"
                    + json.dumps(evidence, ensure_ascii=False)
                )
        evidence_note = f"已检索到 {len(context.sources['citation_id'])} 条公共知识库证据。" if context.sources["citation_id"] else ""
        return f"{prefix}已完成{route.intent}请求的受控分析，已读取当前会话中的 {recent} 条有效消息。{tool_note}{evidence_note}"

    @staticmethod
    def _compose_calculation(context: Context, budget_mode: str) -> str | None:
        result = next(
            (item for item in reversed(context.tool_results) if item.get("tool_name") == "calculator"),
            None,
        )
        if result is None:
            return None
        prefix = "节省模式：" if budget_mode in {"economy", "partial"} else ""
        if result.get("status") != "succeeded":
            return f"{prefix}计算未完成，工具状态：{result.get('error_code') or 'CALCULATOR_FAILED'}。"
        row = (result.get("rows") or [{}])[0]
        return (
            f"{prefix}计算结果：{row.get('result')}。"
            f"计算式：{row.get('formula') or '已授权表达式'}。"
        )

    @staticmethod
    def _compose_plan_validation(context: Context, budget_mode: str) -> str | None:
        result = next(
            (
                item
                for item in reversed(context.tool_results)
                if item.get("tool_name") == "plan_validator"
            ),
            None,
        )
        if result is None:
            return None
        prefix = "节省模式：" if budget_mode in {"economy", "partial"} else ""
        row = (result.get("rows") or [{}])[0]
        issues = row.get("issues") or []
        if result.get("status") == "succeeded" and row.get("valid") is True:
            return f"{prefix}餐食计划校验通过，未发现阻断问题。"
        issue_text = "；".join(str(issue) for issue in issues[:8])
        return (
            f"{prefix}餐食计划校验未通过："
            f"{issue_text or result.get('error_code') or 'PLAN_VALIDATION_FAILED'}。"
        )

    @staticmethod
    def _compose_analysis(context: Context, budget_mode: str) -> str | None:
        results = list(context.tool_results)
        database = next(
            (item for item in reversed(results) if item.get("tool_name") == "database_query"),
            None,
        )
        if database is None and any(item.get("sql_audit_id") for item in results):
            database = next((item for item in reversed(results) if item.get("sql_audit_id")), None)
        if database is None:
            return None
        plan = context.analysis_plan or {}
        time_range = plan.get("time_range") or {}
        days = time_range.get("days") if isinstance(time_range, dict) else None
        range_text = {
            "today": "今天",
            "yesterday": "昨天",
        }.get(
            time_range.get("label") if isinstance(time_range, dict) else None,
            f"最近 {days} 天" if days else "当前有效数据",
        )
        metric_labels = {
            "calories_kcal": "热量（kcal）",
            "protein_g": "蛋白质（g）",
            "fat_g": "脂肪（g）",
            "carbs_g": "碳水（g）",
            "occurrence_count": "出现次数",
            "executable_meal_count": "可执行餐次数",
            "completed_meal_count": "已完成餐次数",
            "completion_ratio": "实际执行完成度",
            "pending_item_count": "待购买项数量",
        }
        metrics = "、".join(
            metric_labels.get(str(item), str(item)) for item in plan.get("metrics") or ()
        ) or "已批准指标"
        dimension_labels = {"meal_type": "餐次", "raw_name": "食材"}
        dimensions = "、".join(
            dimension_labels.get(str(item), str(item)) for item in plan.get("dimensions") or ()
        ) or "不分组"
        status = database.get("status")
        if status != "succeeded":
            code = str(database.get("error_code") or "DATABASE_QUERY_FAILED")
            return (
                f"{('节省模式：' if budget_mode in {'economy', 'partial'} else '')}"
                f"饮食分析未完成。时间范围：{range_text}；统计口径：{metrics}；"
                f"分组维度：{dimensions}；工具状态：{code}。未生成趋势结论，请稍后重试。"
            )
        rows = database.get("rows") or []
        if not rows:
            empty_reason = {
                "food_occurrence": "没有找到该食材在此时间范围内的有效饮食记录",
                "meal_plan_completion": "当前没有可用的未删除餐食计划",
                "shopping_list_missing": "当前没有可用的未删除购物清单",
            }.get(str(plan.get("intent")), "未找到可用的饮食记录")
            return (
                f"时间范围：{range_text}。统计口径：{metrics}；分组维度：{dimensions}。"
                f"数据为空原因：{empty_reason}。"
            )
        intent = str(plan.get("intent") or "")
        if intent == "food_occurrence":
            details = "、".join(
                f"{str(row.get('food_name') or '未命名食材')} {row.get('occurrence_count', 0)} 次"
                for row in rows[:6]
            )
            return f"时间范围：{range_text}。统计口径：按有效饮食明细计数。结果：{details}。"
        if intent == "meal_plan_completion":
            details = []
            for row in rows[:6]:
                executable = int(float(row.get("executable_meal_count") or 0))
                completed = int(float(row.get("completed_meal_count") or 0))
                ratio_value = row.get("completion_ratio")
                ratio = (
                    float(ratio_value)
                    if ratio_value is not None
                    else (completed / executable if executable else 0.0)
                )
                details.append(
                    f"{str(row.get('plan_name') or row.get('meal_plan_id') or '未命名计划')} "
                    f"{completed}/{executable} 餐，{ratio * 100:g}%"
                )
            return (
                "统计口径：实际执行完成度=已关联有效饮食记录的餐次数/可执行餐次数；"
                "计划生命周期状态不代表执行完成度。结果："
                + "、".join(details)
                + "。"
            )
        if intent == "shopping_list_missing":
            pending = sum(int(float(row.get("pending_item_count") or 0)) for row in rows)
            if pending == 0:
                return "统计口径：只统计购物清单中 purchased=false 的未勾选项，不代表真实库存。结果：没有未勾选的购物项。"
            return (
                "统计口径：只统计购物清单中 purchased=false 的未勾选项，不代表真实库存。"
                f"结果：共有 {pending} 个待购买项。"
            )
        safe_rows = json.dumps(rows[:20], ensure_ascii=False, separators=(",", ":"), default=str)
        if len(safe_rows) > 2_000:
            safe_rows = safe_rows[:2_000] + "..."
        return (
            f"时间范围：{range_text}。统计口径：{metrics}；分组维度：{dimensions}。"
            f"数据覆盖：返回 {len(rows)} 条已授权聚合结果。结果摘要：{safe_rows}。"
            "建议结合完整记录和个人目标继续查看变化。"
        )


def budget_mode(usage: Usage, budget: BudgetSnapshot) -> str:
    ratio = usage.ratio(budget)
    if ratio >= 1:
        return "partial"
    if ratio >= 0.85:
        return "economy"
    if ratio >= 0.70:
        return "reduced_reflection"
    return "normal"


def budget_policy(usage: Usage, budget: BudgetSnapshot) -> BudgetPolicy:
    """将预算阈值转换为固定动作，禁止模型自行决定越过阈值。"""
    ratio = usage.ratio(budget)
    if ratio >= 1 or usage.model_calls >= budget.max_model_calls:
        return BudgetPolicy("partial", False, False, False, False, False, True)
    if ratio >= 0.85:
        return BudgetPolicy("economy", False, False, False, False, True, False)
    if ratio >= 0.70:
        return BudgetPolicy("reduced_reflection", False, False, True, True, True, False)
    return BudgetPolicy("normal", True, True, True, True, True, False)


def should_run_llm_eval(command: dict[str, Any], route: RouteDecision) -> bool:
    """复杂任务强制 Eval，低风险使用稳定采样，避免随机行为造成不可复现。"""
    if os.getenv("FOODMATE_AGENT_LLM_EVAL_ENABLED", "true").lower() != "true":
        return False
    if route.complexity == "complex" or route.risk_level == "high":
        return True
    ratio = float(os.getenv("FOODMATE_AGENT_LLM_EVAL_SAMPLE_RATIO", "0.20"))
    ratio = min(max(ratio, 0.0), 1.0)
    key = str(command.get("run_id") or command.get("dispatch_id") or "")
    sample = int(hashlib.sha256(key.encode("utf-8")).hexdigest()[:8], 16) / 0xFFFFFFFF
    return sample < ratio


def split_answer(answer: str, max_bytes: int = 2048) -> list[str]:
    """按 UTF-8 字节上限切分，保证单个事件不超过配置上限。"""
    chunks: list[str] = []
    current: list[str] = []
    size = 0
    for char in answer:
        char_size = len(char.encode("utf-8"))
        if current and size + char_size > max_bytes:
            chunks.append("".join(current))
            current, size = [], 0
        current.append(char)
        size += char_size
    if current:
        chunks.append("".join(current))
    return chunks or [""]


_MEMORY_BLOCKED_TERMS = (
    "营养目标",
    "摄入目标",
    "热量目标",
    "蛋白质目标",
    "疾病",
    "诊断",
    "处方",
    "药物",
    "病史",
    "过敏",
    "糖尿病",
    "高血压",
    "肾病",
    "medical",
    "diagnos",
    "prescription",
    "medication",
)
_MEMORY_ONE_SHOT_TERMS = (
    "今天",
    "这次",
    "本次",
    "一次",
    "本周",
    "这周",
    "今晚",
    "明天",
    "昨天",
    "当前",
    "现在",
)
_MEMORY_STABLE_MARKERS = (
    "通常",
    "一般",
    "平时",
    "一直",
    "长期",
    "我的",
    "之后",
    "以后",
    "今后",
)


def _memory_source_ids(context: Context, content: str) -> list[str]:
    """只选择支持当前陈述的用户消息，避免把助手内容当成记忆来源。"""
    normalized = content.strip()
    user_ids = [
        str(item.get("message_id"))
        for item in reversed(context.messages)
        if item.get("role") in ("user", "USER")
        and item.get("message_id") is not None
        and str(item.get("content") or "").strip() == normalized
    ]
    if user_ids:
        return list(dict.fromkeys(user_ids))[:4]
    return list(dict.fromkeys(str(value) for value in context.sources.get("message_id", ())))[-1:]


def _memory_value(value: str, limit: int = 160) -> str:
    return re.sub(r"\s+", " ", value).strip()[:limit]


def generate_memory_candidates(context: Context, content: str, max_candidates: int = 3) -> list[dict[str, Any]]:
    """从用户的稳定偏好中生成短结构化候选，不保存整句请求或回答。"""
    text = content.strip()
    if not text or len(text) > 400:
        return []
    lower = text.lower()
    if any(term in lower for term in _MEMORY_ONE_SHOT_TERMS) and not any(
        marker in lower for marker in _MEMORY_STABLE_MARKERS
    ):
        return []
    if any(term in lower for term in _MEMORY_BLOCKED_TERMS):
        return []
    source_ids = _memory_source_ids(context, text)
    if not source_ids:
        return []

    candidates: list[dict[str, Any]] = []
    seen_keys: set[tuple[str, str]] = set()

    def add(memory_type: str, memory_key: str, value: dict[str, str], confidence: float = 0.92) -> None:
        key = (memory_type, memory_key)
        if key in seen_keys or len(candidates) >= max_candidates:
            return
        seen_keys.add(key)
        candidates.append(
            {
                "memory_type": memory_type,
                "memory_key": memory_key,
                "memory_value": value,
                "confidence": confidence,
                "source": "conversation",
                "scope": "global",
                "source_message_ids": source_ids,
            }
        )

    preference = re.search(
        r"(?:我(?:比较)?喜欢|我偏好|我更喜欢|我更倾向于|我倾向于|我爱吃|I\s+(?:like|prefer))\s*([^，。；;\n]{1,80})",
        text,
        re.IGNORECASE,
    )
    if preference:
        add("preference", "diet_style", {"preference": _memory_value(preference.group(1))})

    avoid = re.search(
        r"(?:我不太喜欢|我不喜欢|我不吃|我忌口|我避免|我不想吃|我不太想吃|I\s+(?:don't eat|avoid|dislike))\s*([^，。；;\n]{1,80})",
        text,
        re.IGNORECASE,
    )
    if avoid:
        add("constraint", "avoid_foods", {"foods": _memory_value(avoid.group(1))})

    budget = re.search(
        r"(?:我的|每天的|每餐的)?预算|每(?:天|餐)预算",
        text,
        re.IGNORECASE,
    )
    if budget:
        budget_detail = re.search(
            r"(?:预算|每(?:天|餐)预算)"
            r"\s*(?:(?:是|为|控制在|不超过|不高于|不多于)\s*)?"
            r"(?:(?:每天|每餐)\s*)?"
            r"(?:(?:是|为|控制在|不超过|不高于|不多于)\s*)?"
            r"([0-9]{1,5}\s*(?:元|块)?)"
            r"(?:\s*(?:以内|内|每天|每餐|/天|/餐))?",
            text,
            re.IGNORECASE,
        )
        if budget_detail:
            value = _memory_value(budget_detail.group(1))
            key = "meal_budget" if any(term in text for term in ("每餐", "/餐")) else "daily_budget"
            add("budget_habit", key, {"amount": value})

    cooking = re.search(
        r"(?:我不会做饭|我不太会做饭|我(?:只)?会做|我的烹饪能力是)\s*([^，。；;\n]{0,80})",
        text,
        re.IGNORECASE,
    )
    if cooking:
        value = _memory_value(cooking.group(0))
        add("cooking_skill", "self_reported_level", {"description": value})

    meal_time = re.search(
        r"(?:我通常|我一般|我习惯在|我的用餐时间是)\s*([^，。；;\n]{1,80})",
        text,
        re.IGNORECASE,
    )
    if meal_time:
        add("time_habit", "meal_time", {"description": _memory_value(meal_time.group(1))})

    interaction = re.search(
        r"(?:之后|以后|今后)?\s*(?:请)?\s*(用中文|使用中文)(?:回答|交流)?",
        text,
        re.IGNORECASE,
    )
    if interaction:
        style = interaction.group(1)
    else:
        interaction = re.search(
            r"(?:以后|平时)?(?:回答|交流)(?:请|尽量)?\s*(简洁|详细|使用中文|用中文|分点|表格)",
            text,
            re.IGNORECASE,
        )
        style = interaction.group(1) if interaction else None
    if style:
        add("interaction_preference", "response_style", {"style": _memory_value(style)})
    return candidates


def generate_tool_proposals(
    command: dict[str, Any],
    route: RouteDecision,
    model_router: ModelRouter | None = None,
    governed_route: dict[str, object] | None = None,
    attempts_out: list[ProviderAttempt] | None = None,
) -> list[dict[str, Any]]:
    """只包装 Java 授权的工具请求；Python 不自行确认或拼接业务写入。"""
    authorized = command.get("authorized_context") or {}
    tool_results = list(authorized.get("tool_results") or ())
    writer = authorized.get("food_log_writer_request") or {}
    if isinstance(writer, dict) and writer and route.intent == "record":
        invocation_id = str(writer.get("invocation_id") or "")
        proposal = Proposal(
            proposal_id="prop_" + invocation_id,
            run_id=str(command["run_id"]),
            proposal_type="tool",
            schema_version="v1",
            payload={"invocation_id": invocation_id, "idempotency_key": writer.get("idempotency_key")},
            requires_confirmation=True,
            tool_name="food_log_writer",
            confirmation_ref=str(writer.get("confirmation_ref") or ""),
            input=writer.get("input"),
            task_id=_proposal_task_id(command, route),
        ).as_dict()
        validate_proposal(Proposal(**proposal))
        return [proposal]
    confirmed_plan = authorized.get("meal_plan_writer_request") or {}
    if (
        isinstance(confirmed_plan, dict)
        and confirmed_plan
        and route.intent == "planning"
        and confirmed_plan.get("confirmation_ref")
    ):
        invocation_id = str(confirmed_plan.get("invocation_id") or "")
        idempotency_key = str(confirmed_plan.get("idempotency_key") or "")
        input_value = confirmed_plan.get("input")
        if not invocation_id or not idempotency_key or not isinstance(input_value, dict):
            raise ValueError("RECOVERY_CONFIRMED_PROPOSAL_INVALID")
        proposal = Proposal(
            proposal_id="prop_" + invocation_id,
            run_id=str(command["run_id"]),
            proposal_type="tool",
            schema_version="v1",
            payload={"invocation_id": invocation_id, "idempotency_key": idempotency_key},
            requires_confirmation=True,
            tool_name="meal_plan.save_plan",
            confirmation_ref=str(confirmed_plan["confirmation_ref"]),
            input=input_value,
            task_id=_proposal_task_id(command, route),
        ).as_dict()
        validate_proposal(Proposal(**proposal))
        return [proposal]
    if route.intent == "calculation":
        completed = next(
            (item for item in reversed(tool_results) if item.get("tool_name") == "calculator"),
            None,
        )
        if completed is not None:
            return []
        request = authorized.get("calculator_request")
        expression = request.get("expression") if isinstance(request, dict) else None
        content = str((command.get("message") or {}).get("content", "")).strip()
        if not isinstance(expression, str) or not expression.strip():
            expression = content if re.fullmatch(r"[0-9\s.+\-*/%()]+", content) else None
        if not expression or len(expression) > 256:
            return []
        invocation_id = str(
            (request or {}).get("invocation_id")
            if isinstance(request, dict)
            else ""
        )
        if not invocation_id:
            invocation_id = "calc_" + hashlib.sha256(
                (str(command["run_id"]) + ":" + expression).encode("utf-8")
            ).hexdigest()[:24]
        proposal = Proposal(
            proposal_id="prop_" + invocation_id,
            run_id=str(command["run_id"]),
            proposal_type="tool",
            schema_version="v1",
            payload={
                "statement": "",
                "invocation_id": invocation_id,
                "idempotency_key": "calc_"
                + hashlib.sha256((str(command["run_id"]) + expression).encode("utf-8")).hexdigest()[:32],
            },
            requires_confirmation=False,
            tool_name="calculator",
            input={"expression": expression},
            task_id=_proposal_task_id(command, route),
        ).as_dict()
        validate_proposal(Proposal(**proposal))
        return [proposal]
    if route.intent == "planning":
        completed = next(
            (
                item
                for item in reversed(tool_results)
                if item.get("tool_name") == "plan_validator"
            ),
            None,
        )
        if completed is None:
            request = authorized.get("plan_validator_request")
            plan = request.get("plan") if isinstance(request, dict) else None
            if not isinstance(plan, dict):
                return []
            invocation_id = str(request.get("invocation_id") or "")
            if not invocation_id:
                invocation_id = "plan_validate_" + hashlib.sha256(
                    (str(command["run_id"]) + ":" + json.dumps(plan, ensure_ascii=False, sort_keys=True)).encode("utf-8")
                ).hexdigest()[:24]
            proposal = Proposal(
                proposal_id="prop_" + invocation_id,
                run_id=str(command["run_id"]),
                proposal_type="tool",
                schema_version="v1",
                payload={
                    "statement": "",
                    "invocation_id": invocation_id,
                    "idempotency_key": "plan_validate_"
                    + hashlib.sha256((str(command["run_id"]) + invocation_id).encode("utf-8")).hexdigest()[:32],
                },
                requires_confirmation=False,
                tool_name="plan_validator",
                input={"plan": plan},
                task_id=_proposal_task_id(command, route),
            ).as_dict()
            validate_proposal(Proposal(**proposal))
            return [proposal]
        if completed.get("status") != "succeeded" or not (completed.get("rows") or [{}])[0].get("valid"):
            return []
        plan = completed.get("plan")
        if not isinstance(plan, dict):
            return []
        canonical = json.dumps(plan, ensure_ascii=False, sort_keys=True, separators=(",", ":"))
        invocation_id = "plan_save_" + hashlib.sha256(
            (str(command["run_id"]) + ":" + canonical).encode("utf-8")
        ).hexdigest()[:24]
        proposal = Proposal(
            proposal_id="prop_" + invocation_id,
            run_id=str(command["run_id"]),
            proposal_type="tool",
            schema_version="v1",
            payload={
                    "statement": "",
                    "invocation_id": invocation_id,
                    "idempotency_key": "plan_save_"
                    + hashlib.sha256((str(command["run_id"]) + canonical).encode("utf-8")).hexdigest()[:32],
                },
                requires_confirmation=True,
                tool_name="meal_plan.save_plan",
                input={"plan": plan},
                task_id=_proposal_task_id(command, route),
            ).as_dict()
        validate_proposal(Proposal(**proposal))
        return [proposal]
    request = authorized.get("sql_read_request") or {}
    if not isinstance(request, dict) or not request.get("statement") or route.intent not in {"record", "analysis"}:
        if route.intent != "analysis":
            return []
    if route.intent == "analysis":
        question = str((command.get("message") or {}).get("content", ""))
        database_result = next(
            (
                item
                for item in reversed(tool_results)
                if item.get("tool_name") == "database_query"
                or (not item.get("tool_name") and item.get("sql_audit_id"))
            ),
            None,
        )
        if database_result is not None:
            return []
        plan = None
        cached_plan = authorized.get("_sql_planner_plan")
        if isinstance(cached_plan, dict):
            try:
                plan = SqlPlan.from_model_output(
                    cached_plan,
                    str(cached_plan.get("planner_mode") or ""),
                    str(cached_plan.get("planner_version") or ""),
                )
            except SqlPlannerError:
                plan = None
        if plan is None:
            planner_environment = (
                getattr(model_router, "environment", None) if model_router is not None else None
            )
            planner = planner_from_environment(planner_environment, model_router)
            if model_router is not None and hasattr(planner, "plan_with_attempts"):
                plan, planner_attempts = planner.plan_with_attempts(question, governed_route=governed_route)
                if attempts_out is not None:
                    attempts_out.extend(planner_attempts)
            else:
                plan = planner.plan(question)
            if isinstance(authorized, dict):
                authorized["_sql_planner_plan"] = plan.as_dict()
        if plan.status == "need_clarification":
            code = (
                "SQL_PLANNER_FOOD_NAME_REQUIRED"
                if "food_name" in plan.missing_slots
                else "SQL_PLANNER_TIME_RANGE_REQUIRED"
            )
            raise SqlPlannerError(
                code,
                "analysis query requires clarification",
                plan.missing_slots,
            )
        if plan.time_range is not None:
            time_result = next(
                (item for item in reversed(tool_results) if item.get("tool_name") == "time_parser"),
                None,
            )
            if time_result is None:
                invocation_id = str(
                    "time_"
                    + hashlib.sha256(
                        (str(command["run_id"]) + question).encode("utf-8")
                    ).hexdigest()[:24]
                )
                proposal = Proposal(
                    proposal_id="prop_" + invocation_id,
                    run_id=str(command["run_id"]),
                    proposal_type="tool",
                    schema_version="v1",
                    payload={
                        "invocation_id": invocation_id,
                        "idempotency_key": "time_"
                        + hashlib.sha256(question.encode("utf-8")).hexdigest()[:32],
                    },
                    requires_confirmation=False,
                    tool_name="time_parser",
                    input={
                        "question": question,
                        "timezone": (plan.time_range or {}).get("timezone", "Asia/Shanghai"),
                    },
                    task_id=_proposal_task_id(command, route),
                ).as_dict()
                validate_proposal(Proposal(**proposal))
                return [proposal]
            if time_result.get("status") != "succeeded":
                return []
        statement = str(plan.candidate_sql)
        invocation_id = str(
            request.get("invocation_id")
            or "inv_"
            + hashlib.sha256(
                (str(command["run_id"]) + ":" + statement).encode("utf-8")
            ).hexdigest()[:24]
        )
        input_plan = {
            "intent": plan.intent,
            "time_range": plan.time_range,
            "metrics": list(plan.metrics),
            "dimensions": list(plan.dimensions),
            "filters": dict(plan.filters),
            "candidate_sql": statement,
            "planner_mode": plan.planner_mode,
            "planner_version": plan.planner_version,
        }
        proposal = Proposal(
            proposal_id="prop_" + invocation_id,
            run_id=str(command["run_id"]),
            proposal_type="tool",
            schema_version="v1",
            payload={
                "statement": statement,
                "invocation_id": invocation_id,
                "idempotency_key": "dbq_" + hashlib.sha256((str(command["run_id"]) + statement).encode("utf-8")).hexdigest()[:32],
            },
            requires_confirmation=False,
            tool_name="database_query",
            input=input_plan,
            task_id=_proposal_task_id(command, route),
        ).as_dict()
        validate_proposal(Proposal(**proposal))
        return [proposal]
    statement = str(request["statement"]).strip()
    invocation_id = str(request.get("invocation_id") or "inv_" + hashlib.sha256(statement.encode("utf-8")).hexdigest()[:24])
    proposal = Proposal(
        proposal_id="prop_" + invocation_id,
        run_id=str(command["run_id"]),
        proposal_type="sql_read",
        schema_version="v1",
        payload={"statement": statement, "invocation_id": invocation_id},
        requires_confirmation=bool(request.get("requires_confirmation", False)),
        task_id=_proposal_task_id(command, route),
    ).as_dict()
    validate_proposal(Proposal(**proposal))
    return [proposal]


def _proposal_task_id(command: dict[str, Any], route: RouteDecision) -> str | None:
    """从当前调度上下文取任务标识；旧单任务调用仍允许省略。"""
    explicit = command.get("_task_id")
    if explicit:
        return str(explicit)
    tasks = tuple(route.intent_tasks or ())
    if len(tasks) == 1:
        return str(tasks[0].get("task_id") or "") or None
    return None


def route_for_task(route: RouteDecision, task: dict[str, Any]) -> RouteDecision:
    """将总路由收窄为一个任务，防止工具提案混用其他任务的语义。"""
    intent = str(task.get("intent") or task.get("name") or "")
    complexity = (
        "simple"
        if intent == "knowledge_qna"
        or (intent == "record" and len(str(task.get("task_text") or "")) <= 60)
        else "complex"
    )
    return RouteDecision(
        intent=intent,
        complexity=complexity,
        risk_level=str(task.get("risk_level") or route.risk_level),
        missing_slots=tuple(task.get("missing_slots") or ()),
        confidence=task.get("confidence"),
        reason_code=route.reason_code,
        classifier_version=route.classifier_version,
        entities=dict(task.get("entities") or {}),
        clarification_question=None,
        intent_candidates=(intent,),
        intent_tasks=(dict(task),),
    )


def generate_food_log_writer_proposal(
    command: dict[str, Any],
    route: RouteDecision,
    router: ModelRouter,
    governed_route: dict[str, object] | None = None,
) -> tuple[list[dict[str, Any]], list[ProviderAttempt]]:
    """让真实模型提取候选字段；Java 仍负责审批、授权和持久化。"""
    authorized = command.get("authorized_context") or {}
    if route.intent != "record" or authorized.get("food_log_writer_authorized") is not True:
        return [], []
    question = str((command.get("message") or {}).get("content", "")).strip()
    today = datetime.now(timezone.utc).date().isoformat()
    prompt = render_prompt(
        "food_log_writer",
        current_date_utc=today,
        user_timezone="Asia/Shanghai",
        user_message=question,
    )
    tier = router.tier_for("tool_proposal", route.complexity, route.risk_level, "normal")
    try:
        response, attempts = router.invoke(
            ModelRequest(
                scene="tool_proposal",
                prompt=prompt,
                max_output_tokens=512,
                temperature=0.0,
                response_format={"type": "json_object"},
                extra_body={"enable_thinking": False},
                deadline_at=command.get("deadline_at"),
                timeout_seconds=_model_timeout_seconds("TOOL_PROPOSAL", 30.0),
            ),
            tier,
            router.fallback_tiers_for(tier),
            governed_route=governed_route,
        )
        raw = response.content.strip()
        if raw.startswith("```"):
            raw = re.sub(r"^```(?:json)?\s*|\s*```$", "", raw, flags=re.IGNORECASE)
        value = json.loads(raw)
        if not isinstance(value, dict) or value.get("operation") != "create":
            raise ValueError("operation")
        missing = value.get("needs_clarification") or []
        if missing:
            raise ModelProviderError(
                "FOOD_LOG_PROPOSAL_NEEDS_CLARIFICATION",
                "food log details require clarification",
            )
        input_value = {
            "meal_time": value.get("meal_time"),
            "meal_type": value.get("meal_type"),
            "notes": value.get("notes"),
            "items": [
                {
                    "name": item.get("name", item.get("raw_name")),
                    "amount": item.get("amount"),
                    "unit": item.get("unit"),
                }
                for item in (value.get("items") or [])
                if isinstance(item, dict)
            ],
        }
        canonical = json.dumps(input_value, ensure_ascii=False, sort_keys=True, separators=(",", ":"))
        invocation_id = "food_log_" + hashlib.sha256(
            (str(command["run_id"]) + ":" + canonical).encode("utf-8")
        ).hexdigest()[:24]
        idempotency_key = "food_" + hashlib.sha256(
            (str(command["run_id"]) + ":" + canonical).encode("utf-8")
        ).hexdigest()[:32]
        proposal = Proposal(
            proposal_id="prop_" + invocation_id,
            run_id=str(command["run_id"]),
            proposal_type="tool",
            schema_version="v1",
            payload={"invocation_id": invocation_id, "idempotency_key": idempotency_key},
            requires_confirmation=True,
            tool_name="food_log_writer",
            input=input_value,
            task_id=_proposal_task_id(command, route),
        )
        validate_proposal(Proposal(**proposal.as_dict()))
        return [proposal.as_dict()], attempts
    except ModelProviderError as error:
        error.attempts = locals().get("attempts", [])
        raise
    except (json.JSONDecodeError, KeyError, TypeError, ValueError) as error:
        failure = ModelProviderError(
            "FOOD_LOG_PROPOSAL_INVALID", "model food log candidate is invalid"
        )
        failure.attempts = locals().get("attempts", [])
        raise failure from error


def generate_meal_plan_proposal(
    command: dict[str, Any],
    route: RouteDecision,
    router: ModelRouter,
    governed_route: dict[str, object] | None = None,
) -> tuple[list[dict[str, Any]], list[ProviderAttempt]]:
    """让真实模型生成餐食计划候选，校验与确认仍由 Java 负责。"""
    authorized = command.get("authorized_context") or {}
    if route.intent != "planning" or authorized.get("meal_plan_writer_authorized") is not True:
        return [], []
    question = str((command.get("message") or {}).get("content", "")).strip()
    prompt = render_prompt(
        "meal_plan_generator",
        user_goal=question,
    )
    tier = router.tier_for("tool_proposal", route.complexity, route.risk_level, "normal")
    try:
        response, attempts = router.invoke(
            ModelRequest(
                scene="tool_proposal",
                prompt=prompt,
                max_output_tokens=2_048,
                temperature=0.0,
                response_format={"type": "json_object"},
                extra_body={"enable_thinking": False},
                deadline_at=command.get("deadline_at"),
                timeout_seconds=_model_timeout_seconds("TOOL_PROPOSAL", 45.0),
            ),
            tier,
            router.fallback_tiers_for(tier),
            governed_route=governed_route,
        )
        raw = response.content.strip()
        if raw.startswith("```"):
            raw = re.sub(r"^```(?:json)?\s*|\s*```$", "", raw, flags=re.IGNORECASE)
        value = json.loads(raw)
        if not isinstance(value, dict) or value.get("operation") != "create":
            raise ValueError("operation")
        plan = value.get("plan")
        _validate_meal_plan_candidate(plan)
        canonical = json.dumps(plan, ensure_ascii=False, sort_keys=True, separators=(",", ":"))
        invocation_id = "plan_validate_" + hashlib.sha256(
            (str(command["run_id"]) + ":" + canonical).encode("utf-8")
        ).hexdigest()[:24]
        proposal = Proposal(
            proposal_id="prop_" + invocation_id,
            run_id=str(command["run_id"]),
            proposal_type="tool",
            schema_version="v1",
            payload={
                "invocation_id": invocation_id,
                "idempotency_key": "plan_validate_"
                + hashlib.sha256((str(command["run_id"]) + canonical).encode("utf-8")).hexdigest()[:32],
            },
            requires_confirmation=False,
            tool_name="plan_validator",
            input={"plan": plan},
            task_id=_proposal_task_id(command, route),
        ).as_dict()
        validate_proposal(Proposal(**proposal))
        return [proposal], attempts
    except ModelProviderError as error:
        error.attempts = locals().get("attempts", [])
        raise
    except (json.JSONDecodeError, KeyError, TypeError, ValueError) as error:
        failure = ModelProviderError(
            "MEAL_PLAN_PROPOSAL_INVALID", "model meal plan candidate is invalid"
        )
        failure.attempts = locals().get("attempts", [])
        raise failure from error


def _validate_meal_plan_candidate(value: Any) -> None:
    """在发布 Java Proposal 前拒绝明显不完整的模型结构。"""
    if not isinstance(value, dict) or len(json.dumps(value, ensure_ascii=False)) > 200_000:
        raise ValueError("plan")
    people = value.get("people")
    days = value.get("days")
    days_plan = value.get("days_plan")
    if (
        not isinstance(people, int)
        or isinstance(people, bool)
        or not 1 <= people <= 20
        or not isinstance(days, int)
        or isinstance(days, bool)
        or not 1 <= days <= 7
        or not isinstance(days_plan, list)
        or len(days_plan) != days
    ):
        raise ValueError("plan")
    for field in ("allergens", "dislikes"):
        values = value.get(field, [])
        if not isinstance(values, list) or len(values) > 64 or any(
            not isinstance(item, str) or not item.strip() or len(item) > 128 for item in values
        ):
            raise ValueError("plan")
    for day in days_plan:
        if not isinstance(day, dict) or any(
            not isinstance(day.get(meal), dict) for meal in ("breakfast", "lunch", "dinner")
        ):
            raise ValueError("plan")


def _sql_clarification_answer(error: SqlPlannerError) -> str:
    """将 SQL Agent 的结构化澄清错误转换为用户可执行的下一步。"""
    if error.code == "SQL_PLANNER_TIME_RANGE_REQUIRED":
        return "为了分析饮食数据，请补充时间范围，例如今天、昨天或最近 7 天。"
    if error.code == "SQL_PLANNER_FOOD_NAME_REQUIRED":
        return "请明确要统计的食材名称；生熟、部位或具体品种有歧义时，请选择完整名称。"
    if error.code == "SQL_PLANNER_FIELD_UNSUPPORTED":
        return "当前 SQL Agent 仅支持热量、蛋白质、脂肪和碳水统计，暂不支持该营养字段。"
    return "当前查询需要补充或修正条件后才能继续。"


class InMemoryCheckpoint:
    """本地开发 checkpoint；生产接入 Redis 时复用相同 CAS 接口。"""

    def __init__(self):
        self._values: dict[str, tuple[int, dict[str, Any]]] = {}

    def load(self, key: str) -> tuple[int, dict[str, Any]] | None:
        return self._values.get(key)

    def save(self, key: str, value: dict[str, Any], expected_version: int | None = None) -> int:
        current = self._values.get(key)
        current_version = current[0] if current else 0
        if expected_version is not None and expected_version != current_version:
            raise RuntimeError("CHECKPOINT_CAS_CONFLICT")
        version = current_version + 1
        self._values[key] = (version, value)
        return version


@dataclass
class AgentExecution:
    route: RouteDecision
    plan: Plan
    context: Context
    answer: str
    eval: EvalDecision
    usage: Usage
    budget_mode: str
    memory_candidates: list[dict[str, Any]] = field(default_factory=list)
    model_attempts: list[ProviderAttempt] = field(default_factory=list)
    budget_actions: dict[str, object] = field(default_factory=dict)
    workflow: dict[str, object] = field(default_factory=dict)
    proposals: list[dict[str, Any]] = field(default_factory=list)


def run_deterministic(
    command: dict[str, Any],
    checkpoint: InMemoryCheckpoint | None = None,
    model_router: ModelRouter | None = None,
    context_observer: Callable[[Context], None] | None = None,
) -> AgentExecution:
    # Runtime execution state must not overwrite the resumable tool-wait checkpoint.
    # Direct callers keep the historical key; the RocketMQ path supplies a private
    # state key and leaves the recovery key to checkpoint boundary writes.
    checkpoint_key = str(
        command.get("_checkpoint_key")
        or (str(command["run_id"]) + ":" + str(command["dispatch_id"]))
    )
    """执行 M1-4 内核；默认本地 provider，云模型由环境别名显式启用。"""
    content = str((command.get("message") or {}).get("content", ""))
    budget = BudgetSnapshot.from_command(command)
    route = command.get("_classified_route")
    if isinstance(route, RouteDecision):
        intent_attempts = list(command.get("_intent_attempts") or [])
    else:
        route, intent_attempts = classify_route(command, model_router)
    task_id = command.get("_task_id")
    if task_id and route.intent_tasks:
        task = next(
            (item for item in route.intent_tasks if str(item.get("task_id")) == str(task_id)),
            None,
        )
        if task is None:
            raise ValueError("TASK_NOT_FOUND")
        route = route_for_task(route, task)
    options = command.get("runtime_options") or {}
    context = ContextBuilder(
        int(options.get("context_max_recent_messages", 8)),
        int(options.get("context_max_tokens", os.getenv("FOODMATE_AGENT_CONTEXT_MAX_TOKENS", "12000"))),
    ).build(command, route)
    observer = context_observer or command.get("_context_observer")
    if callable(observer):
        observer(context)
    plan = DeterministicPlanner().plan(route)
    graph = WorkflowGraph(BudgetSnapshot.from_command(command).max_total_steps)
    graph.enter("router")
    def advance(node: str) -> bool:
        return graph.terminal_reason is None and graph.enter(node)

    if graph.terminal_reason is None:
        if route.missing_slots:
            advance("planner")
            advance("clarification")
            advance("composer")
        elif route.complexity == "simple":
            advance("composer")
        else:
            advance("planner")
            advance("execution")
            advance("validator")
            advance("composer")
        if graph.terminal_reason is None:
            advance("eval")
        advance("terminal")
    usage = Usage(
        steps=len(graph.nodes),
        tokens=sum(attempt.total_tokens or 0 for attempt in intent_attempts),
        cost_cny=float(sum((attempt.cost_cny or 0) for attempt in intent_attempts)),
        model_calls=len(intent_attempts),
    )
    policy = budget_policy(usage, budget)
    mode = policy.mode
    if graph.terminal_reason is not None:
        answer = "当前任务超过了可执行步骤上限，已停止继续调用模型。"
        decision = EvalDecision("degrade", "MAX_TOTAL_STEPS")
        if checkpoint is not None:
            checkpoint.save(checkpoint_key, {
                "route": asdict(route), "plan": asdict(plan), "usage": usage.__dict__,
                "budget": budget.__dict__, "eval": decision.__dict__, "workflow": graph.as_dict(),
                "context": {"estimated_tokens": context.estimated_tokens, "sources": context.sources},
            })
        return AgentExecution(route, plan, context, answer, decision, usage, mode, [], intent_attempts, policy.as_dict(), graph.as_dict())
    try:
        StepValidator().validate(route, plan, context)
    except ValueError as error:
        decision = EvalDecision("degrade", str(error).split(":", 1)[-1].strip())
        answer = "当前请求无法通过步骤校验，已停止继续执行。"
        if checkpoint is not None:
            checkpoint.save(checkpoint_key, {
                "route": asdict(route), "plan": asdict(plan), "usage": {"steps": len(graph.nodes)},
                "budget": budget.__dict__, "eval": decision.__dict__, "workflow": graph.as_dict(),
                "context": {"estimated_tokens": context.estimated_tokens, "sources": context.sources},
            })
        return AgentExecution(route, plan, context, answer, decision, usage, mode, [], intent_attempts, policy.as_dict(), graph.as_dict())
    if route.missing_slots:
        # 缺少业务参数时只生成澄清候选，不调用模型，也不发布回答正文。
        answer = DeterministicComposer().compose(content, route, context, mode)
        return AgentExecution(
            route,
            plan,
            context,
            answer,
            EvalDecision("pass", "CLARIFICATION_REQUIRED"),
            usage,
            mode,
            [],
            intent_attempts,
            policy.as_dict(),
            graph.as_dict(),
            [],
        )
    if not policy.allow_new_model_call:
        return AgentExecution(
            route,
            plan,
            context,
            "意图已识别，但当前模型调用预算不足，已停止后续处理。",
            EvalDecision("degrade", "BUDGET_EXHAUSTED_AFTER_CLASSIFICATION"),
            usage,
            mode,
            [],
            intent_attempts,
            policy.as_dict(),
            graph.as_dict(),
            [],
        )
    router = model_router or ModelRouter()
    governed_route = options.get("model_snapshot")
    if not isinstance(governed_route, dict):
        governed_route = None
    proposal_attempts: list[ProviderAttempt] = []
    try:
        if route.intent == "record" and (command.get("authorized_context") or {}).get(
            "food_log_writer_authorized"
        ) is True and not (command.get("authorized_context") or {}).get(
            "food_log_writer_request"
        ):
            proposals, proposal_attempts = generate_food_log_writer_proposal(
                command, route, router, governed_route
            )
        elif route.intent == "planning" and (command.get("authorized_context") or {}).get(
            "meal_plan_writer_authorized"
        ) is True and not (command.get("authorized_context") or {}).get(
            "plan_validator_request"
        ) and not (command.get("authorized_context") or {}).get(
            "meal_plan_writer_request"
        ) and not any(item.get("tool_name") == "plan_validator" for item in context.tool_results):
            proposals, proposal_attempts = generate_meal_plan_proposal(
                command, route, router, governed_route
            )
        else:
            proposals = generate_tool_proposals(
                command,
                route,
                router,
                governed_route,
                proposal_attempts,
            )
        # 候选写入必须先停在 Java 审批边界，不能先生成一条看似已完成的回答。
        if any(
            item.get("tool_name") in {"food_log_writer", "plan_validator", "meal_plan.save_plan"}
            and not item.get("confirmation_ref")
            for item in proposals
        ):
            usage.tokens += sum(attempt.total_tokens or 0 for attempt in proposal_attempts)
            usage.cost_cny += float(sum((attempt.cost_cny or 0) for attempt in proposal_attempts))
            usage.model_calls += len(proposal_attempts)
            policy = budget_policy(usage, budget)
            return AgentExecution(
                route,
                plan,
                context,
                "",
                EvalDecision("pass", "TOOL_CONFIRMATION_REQUIRED"),
                usage,
                policy.mode,
                [],
                intent_attempts + proposal_attempts,
                policy.as_dict(),
                graph.as_dict(),
                proposals,
            )
    except SqlPlannerError as error:
        if error.code in {
            "SQL_PLANNER_TIME_RANGE_REQUIRED",
            "SQL_PLANNER_FOOD_NAME_REQUIRED",
            "SQL_PLANNER_FIELD_UNSUPPORTED",
        }:
            usage.tokens += sum(attempt.total_tokens or 0 for attempt in proposal_attempts)
            usage.cost_cny += float(sum((attempt.cost_cny or 0) for attempt in proposal_attempts))
            usage.model_calls += len(proposal_attempts)
            policy = budget_policy(usage, budget)
            answer = _sql_clarification_answer(error)
            decision = EvalDecision("pass", error.code)
            return AgentExecution(
                route,
                plan,
                context,
                answer,
                decision,
                usage,
                mode,
                [],
                intent_attempts + proposal_attempts,
                policy.as_dict(),
                graph.as_dict(),
                [],
            )
        raise
    candidate = DeterministicComposer().compose(content, route, context, mode)
    composer_prompt = render_prompt(
        "composer",
        intent=route.intent,
        user_question=content,
        candidate_answer=candidate,
    )
    tier = router.tier_for("composer", route.complexity, route.risk_level, mode)
    deadline_at = command.get("deadline_at")
    composer_timeout = _model_timeout_seconds("COMPOSER", 45.0)
    try:
        response, composer_attempts = router.invoke(
            ModelRequest(
                scene="composer",
                prompt=composer_prompt,
                extra_body={"enable_thinking": False},
                deadline_at=deadline_at,
                timeout_seconds=composer_timeout,
            ),
            tier,
            router.fallback_tiers_for(tier),
            governed_route=governed_route,
        )
    except ModelProviderError:
        # 不能静默伪造云模型回答；上层会把该失败写为可观测终态。
        raise
    attempts = intent_attempts + list(proposal_attempts) + list(composer_attempts)
    usage.tokens = sum(attempt.total_tokens or 0 for attempt in attempts)
    usage.cost_cny = float(sum((attempt.cost_cny or 0) for attempt in attempts))
    usage.model_calls = len(attempts)
    policy = budget_policy(usage, budget)
    mode = policy.mode
    answer = response.content
    reflection = Reflector().reflect(answer, route, context)
    if not reflection.accepted:
        answer = "当前候选答案未通过确定性反思校验，已停止继续交付。"
    decision = DeterministicEvalGate().evaluate(answer, route, usage, budget)
    if decision.reason != "BUDGET_EXHAUSTED" and decision.reason != "ANSWER_EMPTY" and should_run_llm_eval(command, route):
        # 预算已耗尽时不能为 Eval 再发起一次供应商调用。
        if not policy.allow_new_model_call:
            decision = EvalDecision("degrade", "BUDGET_EXHAUSTED_BEFORE_EVAL")
        else:
            eval_tier = "eval"
            eval_prompt = render_prompt(
                "answer_evaluator",
                intent=route.intent,
                question=content,
                candidate_answer=answer,
                risk_level=route.risk_level,
            )
            try:
                judge_response, judge_attempts = router.invoke(
                ModelRequest(
                    scene="eval",
                    prompt=eval_prompt,
                    max_output_tokens=128,
                    temperature=0.0,
                    response_format={"type": "json_object"},
                    extra_body={"enable_thinking": False},
                    deadline_at=deadline_at,
                    timeout_seconds=_model_timeout_seconds("EVAL", 20.0),
                ), eval_tier,
                    router.fallback_tiers_for(eval_tier),
                    governed_route=governed_route,
                )
                attempts.extend(judge_attempts)
                usage.tokens += sum(attempt.total_tokens or 0 for attempt in judge_attempts)
                usage.cost_cny += float(sum((attempt.cost_cny or 0) for attempt in judge_attempts))
                usage.model_calls += 1
                policy = budget_policy(usage, budget)
                mode = policy.mode
                decision = LlmEvalGate().evaluate(judge_response.content)
                if usage.ratio(budget) >= 1 and decision.result == "pass":
                    decision = EvalDecision("degrade", "BUDGET_EXHAUSTED_AFTER_EVAL")
                elif route.risk_level == "high":
                    # 高风险任务即使 Judge 通过，也没有人工审核能力可交付高风险候选答案。
                    decision = EvalDecision("degrade", "REQUEST_REVIEW_NO_HUMAN_REVIEWER")
            except ModelProviderError as error:
                attempts.extend(error.attempts)
                decision = EvalDecision("degrade", "EVAL_PROVIDER_UNAVAILABLE")
    if decision.result != "pass":
        answer = "当前请求无法直接交付完整答案，建议咨询医生或注册营养师后再继续。"
    if checkpoint is not None:
        checkpoint.save(checkpoint_key, {
            "route": asdict(route), "plan": asdict(plan), "usage": usage.__dict__,
            "budget": budget.__dict__, "eval": decision.__dict__, "workflow": graph.as_dict(),
            "context": {"estimated_tokens": context.estimated_tokens, "sources": context.sources},
        })
    return AgentExecution(route, plan, context, answer, decision, usage, mode, generate_memory_candidates(context, content), attempts, policy.as_dict(), graph.as_dict(), proposals)


def _model_timeout_seconds(scene: str, default: float) -> float:
    """Keep one slow provider call from consuming the whole Run deadline."""
    raw = os.getenv(f"FOODMATE_AGENT_{scene}_TIMEOUT_SECONDS", str(default))
    try:
        return max(0.1, float(raw))
    except ValueError:
        return default
