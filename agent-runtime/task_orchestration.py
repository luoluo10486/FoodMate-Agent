"""多意图任务计划和确定性串行调度。"""

from __future__ import annotations

import hashlib
import json
import re
from dataclasses import dataclass, field
from typing import Any


TASK_PLAN_VERSION = "task-plan-v1"
MAX_TASKS = 5
TASK_ID_PATTERN = re.compile(r"^task-[1-9][0-9]{0,2}$")
TASK_STATUSES = frozenset(
    {
        "pending",
        "ready",
        "waiting_confirmation",
        "waiting_result",
        "completed",
        "failed",
        "skipped",
    }
)
TERMINAL_TASK_STATUSES = frozenset({"completed", "failed", "skipped"})
MISSING_SLOTS = frozenset(
    {"intent", "time_range", "food_name", "meal_type", "amount", "unit", "days", "details"}
)
INTENTS = frozenset(
    {"calculation", "analysis", "planning", "record", "knowledge_qna"}
)


class TaskPlanError(ValueError):
    """任务计划不满足结构或状态机约束。"""


def _digest(value: Any) -> str:
    raw = json.dumps(value, ensure_ascii=False, sort_keys=True, separators=(",", ":"))
    return "sha256:" + hashlib.sha256(raw.encode("utf-8")).hexdigest()


def _copy_task(task: dict[str, Any]) -> dict[str, Any]:
    return json.loads(json.dumps(task, ensure_ascii=False, default=str))


@dataclass(frozen=True)
class TaskPlan:
    """一个 AgentRun 内的有序任务图；模型不能直接改变任务状态。"""

    tasks: tuple[dict[str, Any], ...]
    version: str = TASK_PLAN_VERSION
    current_task_id: str | None = None
    plan_digest: str = field(init=False)

    def __post_init__(self) -> None:
        normalized = []
        for raw_task in self.tasks:
            task = _copy_task(raw_task)
            task.setdefault("status", "pending")
            normalized.append(task)
        copied = tuple(normalized)
        object.__setattr__(self, "tasks", copied)
        if self.version != TASK_PLAN_VERSION:
            raise TaskPlanError("TASK_PLAN_VERSION_INVALID")
        self.validate(copied)
        object.__setattr__(self, "plan_digest", _digest(copied))
        if self.current_task_id is not None and self.current_task_id not in self.ids:
            raise TaskPlanError("TASK_PLAN_CURRENT_TASK_INVALID")

    @classmethod
    def from_route(cls, route: Any) -> "TaskPlan":
        """从路由结果创建计划，并只补充可证明的业务依赖。"""
        raw_tasks = list(getattr(route, "intent_tasks", ()) or ())
        if not raw_tasks:
            raw_tasks = [
                {
                    "task_id": "task-1",
                    "source_order": 1,
                    "task_text": "当前任务",
                    "intent": str(getattr(route, "intent", "")),
                    "confidence": getattr(route, "confidence", None),
                    "entities": dict(getattr(route, "entities", {}) or {}),
                    "missing_slots": list(getattr(route, "missing_slots", ()) or ()),
                    "risk_level": str(getattr(route, "risk_level", "low")),
                    "depends_on": [],
                }
            ]
        normalized = []
        for index, raw in enumerate(raw_tasks, start=1):
            task = _copy_task(raw)
            task.setdefault("task_id", f"task-{index}")
            task.setdefault("source_order", index)
            task.setdefault("task_text", "当前任务")
            task.setdefault("missing_slots", [])
            task.setdefault("depends_on", [])
            task.setdefault("status", "pending")
            task.setdefault("risk_level", "low")
            task["intent"] = task.get("intent") or task.get("name")
            task["depends_on"] = list(task.get("depends_on") or ())
            task["missing_slots"] = list(task.get("missing_slots") or ())
            normalized.append(task)
        _add_inferred_dependencies(normalized)
        return cls(tuple(normalized))

    @property
    def ids(self) -> frozenset[str]:
        return frozenset(str(task["task_id"]) for task in self.tasks)

    @staticmethod
    def validate(tasks: tuple[dict[str, Any], ...] | list[dict[str, Any]]) -> None:
        if not tasks or len(tasks) > MAX_TASKS:
            raise TaskPlanError("TASK_PLAN_SIZE_INVALID")
        ids: set[str] = set()
        orders: set[int] = set()
        dependencies: dict[str, set[str]] = {}
        for task in tasks:
            task_id = task.get("task_id")
            if not isinstance(task_id, str) or not TASK_ID_PATTERN.fullmatch(task_id):
                raise TaskPlanError("TASK_ID_INVALID")
            if task_id in ids:
                raise TaskPlanError("TASK_ID_DUPLICATE")
            ids.add(task_id)
            order = task.get("source_order")
            if isinstance(order, bool) or not isinstance(order, int) or order < 1:
                raise TaskPlanError("TASK_SOURCE_ORDER_INVALID")
            if order in orders:
                raise TaskPlanError("TASK_SOURCE_ORDER_DUPLICATE")
            orders.add(order)
            text = task.get("task_text")
            if not isinstance(text, str) or not text.strip() or len(text) > 1_000:
                raise TaskPlanError("TASK_TEXT_INVALID")
            if task.get("intent") not in INTENTS:
                raise TaskPlanError("TASK_INTENT_INVALID")
            confidence = task.get("confidence")
            if confidence is not None and (
                isinstance(confidence, bool)
                or not isinstance(confidence, (int, float))
                or not 0 <= float(confidence) <= 1
            ):
                raise TaskPlanError("TASK_CONFIDENCE_INVALID")
            entities = task.get("entities")
            if not isinstance(entities, dict):
                raise TaskPlanError("TASK_ENTITIES_INVALID")
            slots = task.get("missing_slots")
            if (
                not isinstance(slots, list)
                or len(slots) != len(set(slots))
                or any(not isinstance(slot, str) or slot not in MISSING_SLOTS for slot in slots)
            ):
                raise TaskPlanError("TASK_MISSING_SLOTS_INVALID")
            if task.get("risk_level") not in {"low", "high"}:
                raise TaskPlanError("TASK_RISK_LEVEL_INVALID")
            status = task.get("status", "pending")
            if status not in TASK_STATUSES:
                raise TaskPlanError("TASK_STATUS_INVALID")
            raw_dependencies = task.get("depends_on")
            if (
                not isinstance(raw_dependencies, list)
                or len(raw_dependencies) != len(set(raw_dependencies))
                or any(
                    not isinstance(dependency, str)
                    or not TASK_ID_PATTERN.fullmatch(dependency)
                    or dependency == task_id
                    for dependency in raw_dependencies
                )
            ):
                raise TaskPlanError("TASK_DEPENDENCY_INVALID")
            dependencies[task_id] = set(raw_dependencies)
        if orders != set(range(1, len(tasks) + 1)):
            raise TaskPlanError("TASK_SOURCE_ORDER_GAP")
        for task_id, raw_dependencies in dependencies.items():
            if not raw_dependencies.issubset(ids):
                raise TaskPlanError("TASK_DEPENDENCY_UNKNOWN")
            if _has_cycle(task_id, dependencies, set(), set()):
                raise TaskPlanError("TASK_DEPENDENCY_CYCLE")

    def as_dict(self) -> dict[str, Any]:
        return {
            "task_plan_version": self.version,
            "plan_digest": self.plan_digest,
            "current_task_id": self.current_task_id,
            "tasks": [_copy_task(task) for task in self.tasks],
            "completed_task_ids": self.ids_by_status("completed"),
            "failed_task_ids": self.ids_by_status("failed"),
            "skipped_task_ids": self.ids_by_status("skipped"),
            "pending_task_ids": [
                task["task_id"]
                for task in self.tasks
                if task.get("status") not in TERMINAL_TASK_STATUSES
            ],
            "task_results_digest": _digest(
                [
                    {"task_id": task["task_id"], "result": task.get("result")}
                    for task in self.tasks
                    if task.get("result") is not None
                ]
            ),
        }

    @classmethod
    def from_dict(cls, value: dict[str, Any]) -> "TaskPlan":
        if not isinstance(value, dict) or not isinstance(value.get("tasks"), list):
            raise TaskPlanError("TASK_PLAN_CHECKPOINT_INVALID")
        return cls(
            tuple(value["tasks"]),
            str(value.get("task_plan_version") or TASK_PLAN_VERSION),
            value.get("current_task_id"),
        )

    def ids_by_status(self, status: str) -> list[str]:
        return [task["task_id"] for task in self.tasks if task.get("status") == status]

    def task(self, task_id: str) -> dict[str, Any]:
        for task in self.tasks:
            if task["task_id"] == task_id:
                return _copy_task(task)
        raise TaskPlanError("TASK_NOT_FOUND")

    def prepare_next(self) -> "TaskPlan":
        """跳过依赖失败的任务，并把最早可执行任务置为 ready。"""
        prepared = self._skip_blocked()
        if prepared.current_task_id is not None:
            current = prepared.task(prepared.current_task_id)
            if current.get("status") in {"ready", "waiting_confirmation", "waiting_result"}:
                return prepared
        for task in prepared.tasks:
            if task.get("status") != "pending":
                continue
            if all(prepared.task(dependency).get("status") == "completed" for dependency in task["depends_on"]):
                return prepared._replace_task(task["task_id"], status="ready", current_task_id=task["task_id"])
        return prepared

    def mark_ready(self, task_id: str) -> "TaskPlan":
        """外部结果已回注，允许当前任务继续生成下一步提案。"""
        return self._replace_task(task_id, status="ready", current_task_id=task_id)

    def mark_waiting_result(self, task_id: str) -> "TaskPlan":
        return self._replace_task(task_id, status="waiting_result", current_task_id=task_id)

    def mark_waiting_confirmation(self, task_id: str, preview: Any) -> "TaskPlan":
        return self._replace_task(
            task_id,
            status="waiting_confirmation",
            preview=preview,
            current_task_id=task_id,
        )

    def clear_current(self) -> "TaskPlan":
        """批量收集多个写任务预览时，允许继续寻找其他就绪任务。"""
        return TaskPlan(self.tasks, self.version, None)

    def mark_completed(self, task_id: str, result: Any) -> "TaskPlan":
        return self._replace_task(task_id, status="completed", result=result, current_task_id=None)

    def mark_failed(self, task_id: str, error_code: str) -> "TaskPlan":
        return self._replace_task(
            task_id,
            status="failed",
            error_code=str(error_code),
            current_task_id=None,
        )._skip_blocked()

    def mark_skipped(self, task_id: str, reason: str) -> "TaskPlan":
        return self._replace_task(
            task_id,
            status="skipped",
            error_code=str(reason),
            current_task_id=None,
        )

    def all_terminal(self) -> bool:
        return all(task.get("status") in TERMINAL_TASK_STATUSES for task in self.tasks)

    def _skip_blocked(self) -> "TaskPlan":
        plan = self
        changed = True
        while changed:
            changed = False
            for task in plan.tasks:
                if task.get("status") not in {"pending", "ready"}:
                    continue
                dependencies = [plan.task(dependency) for dependency in task["depends_on"]]
                failed = next(
                    (
                        dependency
                        for dependency in dependencies
                        if dependency.get("status") in {"failed", "skipped"}
                    ),
                    None,
                )
                if failed is not None:
                    plan = plan.mark_skipped(
                        task["task_id"], f"DEPENDENCY_{failed['task_id']}_FAILED"
                    )
                    changed = True
                    break
        return plan

    def _replace_task(self, task_id: str, current_task_id: str | None = None, **updates: Any) -> "TaskPlan":
        found = False
        tasks = []
        for task in self.tasks:
            if task["task_id"] == task_id:
                found = True
                current_status = task.get("status")
                next_status = updates.get("status", current_status)
                if not _valid_transition(current_status, next_status):
                    raise TaskPlanError("TASK_STATUS_TRANSITION_INVALID")
                changed = _copy_task(task)
                changed.update(updates)
                tasks.append(changed)
            else:
                tasks.append(_copy_task(task))
        if not found:
            raise TaskPlanError("TASK_NOT_FOUND")
        return TaskPlan(tuple(tasks), self.version, current_task_id)


def _valid_transition(current: str, target: str) -> bool:
    if current == target:
        return True
    if current in TERMINAL_TASK_STATUSES:
        return False
    return target in TASK_STATUSES


def _has_cycle(
    task_id: str,
    dependencies: dict[str, set[str]],
    visiting: set[str],
    visited: set[str],
) -> bool:
    if task_id in visiting:
        return True
    if task_id in visited:
        return False
    visiting.add(task_id)
    if any(
        _has_cycle(dependency, dependencies, visiting, visited)
        for dependency in dependencies.get(task_id, ())
    ):
        return True
    visiting.remove(task_id)
    visited.add(task_id)
    return False


def _add_inferred_dependencies(tasks: list[dict[str, Any]]) -> None:
    """只补充业务上明确的前置关系，避免把并列请求错误串行化。"""
    for task in tasks:
        if task["depends_on"]:
            continue
        if task["intent"] == "planning":
            candidates = [item for item in tasks if item["intent"] == "analysis" and item["source_order"] < task["source_order"]]
        elif task["intent"] == "analysis":
            candidates = [item for item in tasks if item["intent"] == "record" and item["source_order"] < task["source_order"]]
        else:
            candidates = []
        if candidates:
            task["depends_on"] = [max(candidates, key=lambda item: item["source_order"])["task_id"]]
