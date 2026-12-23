import { Link } from 'react-router-dom';
import { Button } from '../ui/button';
import { taskLabel, type MealResult, type TaskProgress, type TaskStatus } from '../../lib/agentTaskProgress';
import styles from './TaskProgressCard.module.css';

const statusLabels: Record<TaskStatus, string> = {
  pending: '等待执行',
  running: '执行中',
  waiting: '待确认',
  completed: '已完成',
  failed: '失败',
  skipped: '已跳过',
  stopped: '未继续',
};

type QueryAction = { onRetryQuery: () => void; disabled?: boolean };

/** 展示服务端任务状态及已确认的饮食结果。 */
export function TaskProgressCard({ progress, ...action }: { progress: TaskProgress } & QueryAction) {
  return (
    <div className={styles.wrap}>
      <section className={styles.card} aria-label="任务进度">
        <h3>任务进度</h3>
        <ol className={styles.steps} aria-live="polite">
          {progress.tasks.map((task) => (
            <li key={task.id} className={styles.step}>
              <span>{taskLabel(task)}</span>
              <span className={styles[task.status]}>
                {task.status === 'failed' && task.intent === 'knowledge_qna'
                  ? '资料检索失败'
                  : statusLabels[task.status]}
              </span>
            </li>
          ))}
        </ol>
      </section>
      {progress.result ? <MealResultCard result={progress.result} {...action} /> : null}
    </div>
  );
}

/** 历史消息和实时结果共用同一张卡片。 */
export function MealResultCard({ result, onRetryQuery, disabled }: { result: MealResult } & QueryAction) {
  if (!result.foodLogId && !result.cancelled) return null;
  const missing =
    result.itemCount != null && result.matchedCount != null
      ? Math.max(0, result.itemCount - result.matchedCount)
      : undefined;
  return (
    <section className={styles.card} aria-label="饮食任务结果">
      <h3>{result.foodLogId ? '饮食记录已保存' : '已取消保存'}</h3>
      {result.foodLogId ? (
        <>
          <p>已保存 1 条饮食记录。</p>
          {result.itemCount != null && result.matchedCount != null ? (
            <p>
              今日共记录 {result.itemCount} 项，{result.matchedCount} 项计入热量
              {result.calories != null ? '，合计 ' + result.calories + ' 千卡' : ''}
              {missing ? '，另有 ' + missing + ' 项未匹配' : ''}。
            </p>
          ) : null}
          {result.retryQuery ? <p>今日摄入暂未查询成功，保存结果已保留。</p> : null}
          {result.recommendation ? (
            <p>
              {result.recommendationFallback ? '晚餐为通用搭配建议，详见本次回复。' : '晚餐建议已生成，详见本次回复。'}
            </p>
          ) : null}
          <div className={styles.actions}>
            <Link to="/analysis?view=records">查看当天明细</Link>
            {result.retryQuery ? (
              <Button type="button" variant="link" size="sm" disabled={disabled} onClick={onRetryQuery}>
                单独查询今日摄入
              </Button>
            ) : null}
          </div>
        </>
      ) : (
        <p>{result.skippedFollowups ? '本次未保存饮食记录，后续摄入查询和晚餐推荐已跳过。' : '本次未保存饮食记录。'}</p>
      )}
    </section>
  );
}
