package fun.fengwk.kkstudio.harness.api.history;

/**
 * Entry Tree 节点负载抽象。
 *
 * <p>每种实现必须能唯一标识自身所属的 {@link EntryType}，以便在追加 Entry 时做强制校验。
 */
public sealed interface EntryPayload
    permits HistoryStartPayload,
        RootPayload,
        SystemPayload,
        TurnStartPayload,
        MessagePayload,
        ModelAttemptFailurePayload,
        NativeCompactionPayload,
        CustomMessagePayload,
        AssistantErrorPayload,
        AssistantAbortedPayload,
        CompactionStartPayload,
        CompactionEndPayload,
        CompactionPayload,
        TurnEndPayload,
        StopPayload,
        NotificationPayload,
        SettingsPayload,
        NativeLaunchPayload,
        NativeTerminalPayload {

  /** 返回该负载对应的 Entry 类型。 */
  EntryType type();
}
