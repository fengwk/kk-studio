package fun.fengwk.kkstudio.harness.api.history;

import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;

/** 携带执行身份与分支设置的起点负载：模型 Turn 起点、父 Thread 压缩协调起点或原生执行启动。 */
public sealed interface HistoryStartPayload extends EntryPayload, IdentityPayload
    permits TurnStartPayload, CompactionStartPayload, NativeLaunchPayload {

  BranchSettings settings();
}
