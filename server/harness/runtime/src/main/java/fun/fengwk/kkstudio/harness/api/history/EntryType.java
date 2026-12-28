package fun.fengwk.kkstudio.harness.api.history;

/** Session Entry Tree 中 Entry 的最终语义类型。 */
public enum EntryType {
  /** Session 语义根，唯一且无 parent，携带初始 branch settings。 */
  ROOT,
  /** 请求上下文基线与只追加变化；只允许位于回合边界。 */
  SYSTEM,
  /** 一次 Model response turn 的完整 branch settings 快照与启动原因。 */
  TURN_START,
  /** 对话消息；具体结构由 payload 子类型决定。 */
  MESSAGE,
  /** Model retry failure audit node：透明、不属于对话语义，也不关闭 Turn。 */
  MODEL_ATTEMPT_FAILURE,
  /** Immutable Driver-reported native compaction audit; not a Builtin summary. */
  NATIVE_COMPACTION,
  /** 由业务扩展注入的对话消息。 */
  CUSTOM_MESSAGE,
  /** Provider/Assistant-side 错误审计。 */
  ASSISTANT_ERROR,
  /** 用户主动 stop 的 assistant turn：仅保存安全 text/thinking，绝不包含 tool call。 */
  ASSISTANT_ABORTED,
  /** 父 Thread 压缩协调的非 Turn 起点：冻结 SUMMARY 切分或 NATIVE 请求。 */
  COMPACTION_START,
  /** 父 Thread 压缩协调的非 Turn 终点：关闭对应的 COMPACTION_START。 */
  COMPACTION_END,
  /** SUMMARY 压缩的 durable 摘要结果：只出现在 COMPACTION_START 与 COMPACTION_END 之间。 */
  COMPACTION,
  /** 一次 Model response turn 的关闭结果与 continuation obligation。 */
  TURN_END,
  /** 系统通知 Entry：可位于回合之间或 INPUT 输入段，对模型是上下文，不提升权限。 */
  NOTIFICATION,
  /** 安全边界上 append 的 branch settings 应用快照：不参与 turn grammar，不调度模型。 */
  SETTINGS,
  /** 无模型停止边界：仅位于回合之间，作为停止回执锚点并终止续写义务，不是 Turn 边界。 */
  STOP,
  /** 原生普通输入的启动事实：位于回合之间，作为启动/控制/退出/回执锚点，直到模型步骤证据另写 TURN_START。 */
  NATIVE_LAUNCH,
  /** 未开启任何模型回合的原生执行终止事实：位于回合之间，不伪造 TURN_END。 */
  NATIVE_TERMINAL;

  /** 是否为 Session Tree 的语义根。 */
  public boolean isRoot() {
    return this == ROOT;
  }

  /**
   * 是否为可透明越过的回合间控制节点：解析回合锚点（headIgnoringTrailingControlEntries）时跳过。 STOP 与
   * COMPACTION_START/COMPACTION_END 不在此列。
   */
  public boolean isControl() {
    return this == NOTIFICATION || this == SETTINGS || this == NATIVE_COMPACTION;
  }
}
