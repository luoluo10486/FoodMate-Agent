type RecordValue = Record<string, unknown>;

export type TaskStatus = 'pending' | 'running' | 'waiting' | 'completed' | 'failed' | 'skipped' | 'stopped';

export type AgentTask = {
  id: string;
  intent: string;
  text: string;
  order: number;
  status: TaskStatus;
  reason?: string;
};

export type MealResult = {
  foodLogId?: string;
  itemCount?: number;
  matchedCount?: number;
  calories?: number;
  retryQuery: boolean;
  cancelled: boolean;
  skippedFollowups: boolean;
  recommendation: boolean;
  recommendationFallback: boolean;
};

export type TaskProgress = {
  runId: string;
  tasks: AgentTask[];
  result?: MealResult;
};

function record(value: unknown): RecordValue | undefined {
  return value && typeof value === 'object' && !Array.isArray(value) ? (value as RecordValue) : undefined;
}

function text(value: unknown): string {
  return typeof value === 'string' ? value : '';
}

function number(value: unknown): number | undefined {
  if (typeof value !== 'number' && (typeof value !== 'string' || !value.trim())) return undefined;
  const parsed = Number(value);
  return Number.isFinite(parsed) && parsed >= 0 ? parsed : undefined;
}

const taskStatuses: Record<string, TaskStatus> = {
  'run.task_started': 'running',
  'run.task_waiting_result': 'running',
  'run.task_waiting_confirmation': 'waiting',
  'run.task_completed': 'completed',
  'run.task_failed': 'failed',
  'run.task_skipped': 'skipped',
};

/** 只使用计划和任务事件更新步骤，工具提案的完成不代表业务写入成功。 */
export function applyTaskEvent(
  current: TaskProgress | undefined,
  runId: string,
  type: string,
  payload: RecordValue,
): TaskProgress | undefined {
  let progress = current?.runId === runId ? current : undefined;
  const plan =
    type === 'run.routed'
      ? payload.intent_tasks
      : type === 'run.tasks_planned' || type === 'run.planned'
        ? payload.tasks
        : undefined;
  if (Array.isArray(plan)) {
    const previous = new Map(progress?.tasks.map((task) => [task.id, task]));
    const tasks = plan.flatMap((value, index): AgentTask[] => {
      const item = record(value);
      const id = text(item?.task_id);
      if (!id) return [];
      return [
        {
          id,
          intent: text(item?.intent),
          text: text(item?.task_text),
          order: number(item?.source_order) ?? index + 1,
          status: previous.get(id)?.status ?? 'pending',
          reason: previous.get(id)?.reason,
        },
      ];
    });
    if (tasks.length) progress = { ...progress, runId, tasks: tasks.sort((a, b) => a.order - b.order) };
  }
  if (!progress) return undefined;

  const status = taskStatuses[type];
  const taskId = text(payload.task_id);
  if (status && taskId) {
    progress = {
      ...progress,
      tasks: progress.tasks.map((task) =>
        task.id === taskId ? { ...task, status, reason: text(payload.error_code) || undefined } : task,
      ),
    };
  }
  if (type === 'run.cancelled' || type === 'run.failed' || type === 'run.superseded') {
    progress = {
      ...progress,
      tasks: progress.tasks.map((task) =>
        ['pending', 'running', 'waiting'].includes(task.status) ? { ...task, status: 'stopped' } : task,
      ),
    };
  }
  if (type === 'run.completed' && progress.tasks.some((task) => task.intent === 'record')) {
    progress = { ...progress, result: mealResultFromPayload(payload, progress.tasks) };
  }
  return progress;
}

/** 从终态或已保存的助手消息恢复饮食事实。 */
export function mealResultFromPayload(payload: RecordValue, tasks: AgentTask[] = []): MealResult {
  const results = Array.isArray(payload.task_results) ? payload.task_results.map(record).filter(Boolean) : [];
  const summary = results
    .filter((result): result is RecordValue => Boolean(result))
    .filter((result) => ['success', 'succeeded'].includes(text(result.status)))
    .filter((result) => result.tool_name === 'database_query')
    .flatMap((result) => (Array.isArray(result.rows) ? result.rows.map(record) : []))
    .find((row) => row && 'item_count' in row && 'matched_count' in row && 'calories_kcal' in row);
  const foodLogId = text(payload.food_log_id) || undefined;
  const reasons = Array.isArray(payload.skipped_reasons) ? payload.skipped_reasons.map(record) : [];
  const cancelled =
    payload.write_skipped === true ||
    tasks.some((task) => task.reason === 'TOOL_CONFIRMATION_REJECTED') ||
    reasons.some((reason) => reason?.reason === 'TOOL_CONFIRMATION_REJECTED');
  const skippedFollowups = tasks.length
    ? tasks.some(
        (task) => task.intent === 'analysis' && /当天|今天|今日/.test(task.text) && task.status === 'skipped',
      ) && tasks.some((task) => task.intent === 'knowledge_qna' && /晚餐/.test(task.text) && task.status === 'skipped')
    : cancelled && (number(record(payload.task_summary)?.skipped) ?? 0) >= 3;
  const answer = text(payload.answer);
  return {
    foodLogId,
    itemCount: number(summary?.item_count),
    matchedCount: number(summary?.matched_count),
    calories: number(summary?.calories_kcal),
    retryQuery: payload.retry_daily_query === true,
    cancelled,
    skippedFollowups,
    recommendation:
      Boolean(foodLogId) &&
      (tasks.some((task) => task.intent === 'knowledge_qna' && /晚餐/.test(task.text) && task.status === 'completed') ||
        /晚餐可以|晚餐建议/.test(answer)),
    recommendationFallback: answer.includes('通用搭配建议'),
  };
}

/** 仅识别带有保存或拒绝事实的历史消息。 */
export function storedMealResult(value: string | undefined): MealResult | undefined {
  if (!value) return undefined;
  try {
    const payload = record(JSON.parse(value));
    if (!payload) return undefined;
    // 餐食计划也使用 write_skipped，不能把其取消结果渲染成饮食记录。
    if (
      !payload.food_log_id &&
      (payload.resource_type === 'meal_plan' || payload.meal_plan_id || /餐食计划|饮食计划/.test(text(payload.answer)))
    )
      return undefined;
    const result = mealResultFromPayload(payload);
    return result.foodLogId || result.cancelled ? result : undefined;
  } catch {
    return undefined;
  }
}

/** 终态回读可能早于 SSE 回放结束，使用持久化任务事实补齐步骤。 */
export function restoreCompletedTaskProgress(progress: TaskProgress, value: string): TaskProgress {
  let payload: RecordValue | undefined;
  try {
    payload = record(JSON.parse(value));
  } catch {
    return progress;
  }
  if (!payload) return progress;

  const facts = new Map<string, { status: TaskStatus; reason?: string }>();
  if (Array.isArray(payload.task_results)) {
    for (const value of payload.task_results) {
      const result = record(value);
      const id = text(result?.task_id);
      const status = text(result?.status);
      if (id && ['success', 'succeeded', 'failed', 'skipped'].includes(status)) {
        facts.set(id, { status: ['success', 'succeeded'].includes(status) ? 'completed' : (status as TaskStatus) });
      }
    }
  }
  for (const [values, status] of [
    [payload.failure_reasons, 'failed'],
    [payload.skipped_reasons, 'skipped'],
  ] as const) {
    if (!Array.isArray(values)) continue;
    for (const value of values) {
      const reason = record(value);
      const id = text(reason?.task_id);
      if (id) facts.set(id, { status, reason: text(reason?.reason) || undefined });
    }
  }
  const tasks = progress.tasks.map((task) => ({
    ...task,
    ...(facts.get(task.id) ?? { status: 'stopped' as const }),
  }));
  return {
    ...progress,
    tasks,
    result: tasks.some((task) => task.intent === 'record') ? mealResultFromPayload(payload, tasks) : progress.result,
  };
}

/** 优先使用计划中的具体餐次，其余意图使用通用名称。 */
export function taskLabel(task: AgentTask): string {
  if (task.intent === 'record') {
    const meal = task.text.match(/早餐|午餐|晚餐|加餐/)?.[0];
    return meal ? '记录' + meal : '记录饮食';
  }
  if (task.intent === 'analysis' && /当天|今天|今日/.test(task.text)) return '查询当天摄入';
  if (task.intent === 'knowledge_qna' && /晚餐/.test(task.text)) return '推荐晚餐';
  const labels: Record<string, string> = {
    calculation: '计算',
    analysis: '分析',
    planning: '制定计划',
    knowledge_qna: '查询知识',
  };
  return labels[task.intent] ?? '处理任务';
}
