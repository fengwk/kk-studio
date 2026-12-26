package fun.fengwk.kkstudio.harness.api.thread;

/**
 * Thread 活动四态（{@link #RUNNING} / {@link #EXIT_PENDING} / {@link #WAITING} / {@link #IDLE}）。
 *
 * <p>不持久化在 {@code ThreadState} 上，由同一事务内读取的执行事实（活跃步骤、待推进义务、子任务与 Driver 等待、未确认退出、输入需求）结合执行控制 {@code
 * ThreadExecutionControl}（{@code RUNNABLE} / {@code STOPPED}）计算；STOP 不直接把它写成固定值，但会参与分支判定。
 *
 * <ul>
 *   <li>{@link #RUNNING}：本地活跃步骤未结束（未关闭的自有 open turn、非等待中的 Driver 执行等），或有待推进义务（续作、owner
 *       压缩或输入需求）且无未完成子任务/Driver 等待，或 RUNNABLE 下二者同时存在。
 *   <li>{@link #EXIT_PENDING}：没有本地活跃步骤，但有未确认退出，或 STOPPED 下仍有未完成的子任务 / shell / Driver 等待。
 *   <li>{@link #WAITING}：非 STOPPED 且无待推进义务，但有未完成的子任务 / shell 或 Driver 等待返回，本地已让出执行（不计自己入向 join）。
 *   <li>{@link #IDLE}：无本地活跃步骤、待推进义务、未完成的子任务 / shell / Driver 等待，也没有未确认退出（STOPPED 下 owner 压缩仍算
 *       RUNNING）。
 * </ul>
 *
 * <p>{@code executionControl} 参与判定（例如有子任务等待时 STOPPED 归为 {@link #EXIT_PENDING} 而 RUNNABLE 归为 {@link
 * #RUNNING}）；{@link #EXIT_PENDING} 不等同 {@link #IDLE}，也不放宽 Join 或输入门禁。
 */
public enum ThreadRuntimeStatus {
  /** 本地活跃步骤未结束，或有待推进义务且无需等待外部子任务/Driver 返回。 */
  RUNNING,

  /** 无本地活跃步骤，但有未确认退出，或 STOPPED 下仍有未完成子任务 / shell / Driver 等待。 */
  EXIT_PENDING,

  /** 非 STOPPED 且无待推进义务，但有未完成子任务 / shell 或 Driver 等待返回。 */
  WAITING,

  /** 当前 Thread 没有活跃步骤、待推进义务、未完成子任务/Driver 等待或未确认退出。 */
  IDLE
}
