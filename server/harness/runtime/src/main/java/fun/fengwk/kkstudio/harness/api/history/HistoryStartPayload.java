package fun.fengwk.kkstudio.harness.api.history;

import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;

import java.util.UUID;

/** 携带执行身份与分支设置的起点负载：模型 Turn 起点或父 Thread 压缩协调起点。 */
public sealed interface HistoryStartPayload extends EntryPayload
    permits TurnStartPayload, CompactionStartPayload {

  BranchSettings settings();

  UUID ownerThreadId();

  TurnIdentity identity();
}
