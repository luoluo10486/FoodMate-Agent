import { describe, expect, it } from 'vitest';
import {
  applyTaskEvent,
  restoreCompletedTaskProgress,
  storedMealResult,
  taskLabel,
  type TaskProgress,
} from './agentTaskProgress';

const tasks = [
  { task_id: 'task-1', source_order: 1, intent: 'record', task_text: '记录早餐' },
  { task_id: 'task-2', source_order: 2, intent: 'analysis', task_text: '查询当天摄入' },
  { task_id: 'task-3', source_order: 3, intent: 'knowledge_qna', task_text: '推荐晚餐' },
];

function planned(): TaskProgress {
  return applyTaskEvent(undefined, 'run-1', 'run.tasks_planned', { tasks })!;
}

describe('饮食任务进度', () => {
  it('保留计划顺序和待确认状态，完成后读取实际统计', () => {
    let progress = planned();
    expect(progress.tasks.map(taskLabel)).toEqual(['记录早餐', '查询当天摄入', '推荐晚餐']);
    progress = applyTaskEvent(progress, 'run-1', 'run.task_waiting_confirmation', { task_id: 'task-1' })!;
    expect(progress.tasks[0].status).toBe('waiting');
    for (const task of tasks) {
      progress = applyTaskEvent(progress, 'run-1', 'run.task_completed', { task_id: task.task_id })!;
    }
    progress = applyTaskEvent(progress, 'run-1', 'run.completed', {
      food_log_id: '12',
      task_results: [
        {
          status: 'succeeded',
          tool_name: 'database_query',
          rows: [{ item_count: 5, matched_count: 4, calories_kcal: '650.5' }],
        },
      ],
    })!;
    expect(progress.result).toMatchObject({
      foodLogId: '12',
      itemCount: 5,
      matchedCount: 4,
      calories: 650.5,
      recommendation: true,
      retryQuery: false,
    });
  });

  it('明确区分拒绝和依赖跳过，取消后不生成保存事实', () => {
    let progress = planned();
    progress = applyTaskEvent(progress, 'run-1', 'run.task_skipped', {
      task_id: 'task-1',
      error_code: 'TOOL_CONFIRMATION_REJECTED',
    })!;
    for (const task of tasks.slice(1)) {
      progress = applyTaskEvent(progress, 'run-1', 'run.task_skipped', {
        task_id: task.task_id,
        error_code: 'TASK_DEPENDENCY_FAILED',
      })!;
    }
    progress = applyTaskEvent(progress, 'run-1', 'run.completed', {})!;
    expect(progress.tasks.map((task) => task.status)).toEqual(['skipped', 'skipped', 'skipped']);
    expect(progress.result).toMatchObject({
      cancelled: true,
      skippedFollowups: true,
      recommendation: false,
      foodLogId: undefined,
    });
  });

  it('查询失败时保留保存结果，并只提供查询重试', () => {
    const progress = applyTaskEvent(planned(), 'run-1', 'run.completed', {
      food_log_id: '12',
      retry_daily_query: true,
      task_results: [{ status: 'failed', tool_name: 'database_query', rows: [] }],
    });
    expect(progress?.result).toMatchObject({ foodLogId: '12', retryQuery: true, itemCount: undefined });
  });

  it('保留知识检索失败时回复中明确给出的通用建议', () => {
    let progress = planned();
    progress = applyTaskEvent(progress, 'run-1', 'run.task_failed', { task_id: 'task-3' })!;
    progress = applyTaskEvent(progress, 'run-1', 'run.completed', {
      food_log_id: '12',
      answer: '晚餐可以考虑蔬菜。暂未检索到可引用资料，这是通用搭配建议。',
    })!;
    expect(progress.result).toMatchObject({ recommendation: true, recommendationFallback: true });
  });

  it('从历史消息恢复结果，并区分单次取消和组合任务跳过', () => {
    expect(storedMealResult('invalid')).toBeUndefined();
    expect(storedMealResult('{"answer":"普通回答"}')).toBeUndefined();
    expect(storedMealResult('{"write_skipped":true,"answer":"已取消保存，本次未修改餐食计划。"}')).toBeUndefined();
    expect(storedMealResult('{"write_skipped":true}')).toMatchObject({ cancelled: true, skippedFollowups: false });
    expect(
      storedMealResult(
        JSON.stringify({
          skipped_reasons: [{ reason: 'TOOL_CONFIRMATION_REJECTED' }],
          task_summary: { skipped: 3 },
        }),
      ),
    ).toMatchObject({ cancelled: true, skippedFollowups: true });
    expect(storedMealResult('{"food_log_id":"12","retry_daily_query":true}')).toMatchObject({
      foodLogId: '12',
      retryQuery: true,
    });
  });

  it('终态先于 SSE 回放结束时，从已保存的事实恢复每个步骤', () => {
    const partial = applyTaskEvent(planned(), 'run-1', 'run.task_waiting_confirmation', { task_id: 'task-1' })!;
    const cancelled = restoreCompletedTaskProgress(
      partial,
      JSON.stringify({
        skipped_reasons: [
          { task_id: 'task-1', reason: 'TOOL_CONFIRMATION_REJECTED' },
          { task_id: 'task-2', reason: 'TOOL_STEP_SKIPPED' },
          { task_id: 'task-3', reason: 'TOOL_STEP_SKIPPED' },
        ],
      }),
    );
    expect(cancelled.tasks.map((task) => task.status)).toEqual(['skipped', 'skipped', 'skipped']);
    expect(cancelled.result).toMatchObject({ cancelled: true, skippedFollowups: true });
    const saved = restoreCompletedTaskProgress(
      partial,
      JSON.stringify({
        food_log_id: '12',
        task_results: [
          { task_id: 'task-1', status: 'success' },
          { task_id: 'task-2', status: 'succeeded' },
        ],
        failure_reasons: [{ task_id: 'task-3', reason: 'TOOL_EXECUTION_FAILED' }],
      }),
    );
    expect(saved.tasks.map((task) => task.status)).toEqual(['completed', 'completed', 'failed']);
    expect(saved.result?.foodLogId).toBe('12');
    expect(restoreCompletedTaskProgress(partial, 'invalid')).toBe(partial);
  });

  it('重新收到计划时保留进度，切换运行时隔离任务', () => {
    const started = applyTaskEvent(planned(), 'run-1', 'run.task_started', { task_id: 'task-1' });
    const replayed = applyTaskEvent(started, 'run-1', 'run.planned', { tasks });
    expect(replayed?.tasks[0].status).toBe('running');
    expect(applyTaskEvent(replayed, 'run-2', 'run.task_completed', { task_id: 'task-1' })).toBeUndefined();
    expect(applyTaskEvent(replayed, 'run-1', 'run.cancelled', {})?.tasks[0].status).toBe('stopped');
  });
});
