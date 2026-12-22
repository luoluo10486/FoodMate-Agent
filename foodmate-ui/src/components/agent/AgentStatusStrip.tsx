import type { AgentDisplayStatus } from '../../types/agent';
import styles from './AgentStatusStrip.module.css';

const steps: Array<{ key: AgentDisplayStatus; label: string; tone: string }> = [
  { key: 'planning', label: 'Planning', tone: 'purple' },
  { key: 'retrieving', label: 'Retrieving', tone: 'blue' },
  { key: 'executing_tools', label: 'Executing', tone: 'orange' },
  { key: 'composing', label: 'Composing', tone: 'gray' },
];

const statusIndex: Record<AgentDisplayStatus, number> = {
  routing: -1,
  planning: 0,
  retrieving: 1,
  executing_tools: 2,
  validating: 2,
  composing: 3,
  waiting_user: 3,
  completed: 4,
  failed: 4,
  cancelled: 4,
  superseded: 4,
};

type AgentStatusStripProps = {
  status: AgentDisplayStatus;
  preserveTones?: boolean;
  failedStep?: AgentDisplayStatus;
  waitingLabel?: string;
  visualState?: 'user-cancelled';
};

export function AgentStatusStrip({
  status,
  preserveTones = false,
  failedStep,
  visualState,
  waitingLabel,
}: AgentStatusStripProps) {
  // 等待用户时，后续工具可能尚未执行，不能将它们标成已经完成。
  if (status === 'waiting_user' && waitingLabel) {
    return (
      <section className={styles.strip} aria-label="Agent 运行状态">
        <strong className={styles.label}>代理流程：</strong>
        <span className={styles.step} role="status">
          {waitingLabel}
        </span>
      </section>
    );
  }
  const currentIndex = statusIndex[status];
  const failedIndex = failedStep ? statusIndex[failedStep] : -1;
  return (
    <section className={styles.strip} aria-label="Agent 运行状态">
      <strong className={styles.label}>代理流程：</strong>
      <div className={styles.steps} role="list">
        {steps.map((step, index) => {
          const failed = status === 'failed' && failedIndex === index;
          const completed = failed
            ? false
            : failedIndex >= 0
              ? index < failedIndex
              : currentIndex > index || status === 'completed';
          const active = !failed && currentIndex === index && !completed;
          const visualTone =
            visualState === 'user-cancelled' ? (index === 0 ? styles.cancelledActive : styles.cancelledPending) : '';
          return (
            <span
              className={`${styles.step} ${styles[step.tone]} ${completed && !preserveTones ? styles.completed : ''} ${active ? styles.active : ''} ${failed ? styles.failed : ''} ${visualTone}`}
              key={step.key}
              role="listitem"
            >
              {step.label}
              <small aria-hidden="true">{failed ? '×' : completed ? '✓' : active ? '●' : '○'}</small>
            </span>
          );
        })}
      </div>
    </section>
  );
}
