import sys
from pathlib import Path
from types import SimpleNamespace
from unittest import TestCase

sys.path.append(str(Path(__file__).parents[1]))

from task_orchestration import TaskPlan, TaskPlanError


def task(task_id, order, intent, dependencies=None):
    return {
        "task_id": task_id,
        "source_order": order,
        "task_text": f"执行{intent}",
        "intent": intent,
        "confidence": 0.9,
        "entities": {},
        "missing_slots": [],
        "risk_level": "low",
        "depends_on": list(dependencies or []),
    }


class TaskPlanTests(TestCase):
    def test_infers_only_explicit_business_dependencies(self):
        route = SimpleNamespace(
            intent_tasks=(
                task("task-1", 1, "analysis"),
                task("task-2", 2, "planning"),
                task("task-3", 3, "record"),
            )
        )

        plan = TaskPlan.from_route(route)

        self.assertEqual([], plan.task("task-1")["depends_on"])
        self.assertEqual(["task-1"], plan.task("task-2")["depends_on"])
        self.assertEqual([], plan.task("task-3")["depends_on"])

    def test_serial_scheduler_runs_ready_tasks_and_skips_failed_dependents(self):
        route = SimpleNamespace(
            intent_tasks=(
                task("task-1", 1, "analysis"),
                task("task-2", 2, "planning", ["task-1"]),
                task("task-3", 3, "record"),
            )
        )
        plan = TaskPlan.from_route(route).prepare_next()
        self.assertEqual("task-1", plan.current_task_id)
        self.assertEqual("ready", plan.task("task-1")["status"])

        plan = plan.mark_failed("task-1", "QUERY_FAILED")
        self.assertEqual("skipped", plan.task("task-2")["status"])
        plan = plan.prepare_next()
        self.assertEqual("task-3", plan.current_task_id)

    def test_completed_dependency_unblocks_next_task_and_round_trips_checkpoint(self):
        plan = TaskPlan(
            (
                task("task-1", 1, "analysis"),
                task("task-2", 2, "planning", ["task-1"]),
            )
        ).prepare_next()
        plan = plan.mark_waiting_result("task-1").mark_completed(
            "task-1", {"status": "succeeded", "rows": [{"value": 1}]}
        )
        restored = TaskPlan.from_dict(plan.as_dict()).prepare_next()

        self.assertEqual("task-2", restored.current_task_id)
        self.assertEqual("ready", restored.task("task-2")["status"])
        self.assertEqual(plan.plan_digest, TaskPlan.from_dict(plan.as_dict()).plan_digest)

    def test_rejects_cycle_and_unknown_task(self):
        with self.assertRaisesRegex(TaskPlanError, "TASK_DEPENDENCY_CYCLE"):
            TaskPlan(
                (
                    task("task-1", 1, "analysis", ["task-2"]),
                    task("task-2", 2, "planning", ["task-1"]),
                )
            )
        with self.assertRaisesRegex(TaskPlanError, "TASK_DEPENDENCY_UNKNOWN"):
            TaskPlan((task("task-1", 1, "analysis", ["task-2"]),))
