package fun.fengwk.kkstudio.harness.builtin.request;

import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.api.entry.ModelSelection;
import fun.fengwk.kkstudio.harness.api.entry.TurnStartReason;
import fun.fengwk.kkstudio.harness.api.history.EntryPath;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.thread.ThreadKind;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.builtin.port.BuiltinExecution;
import fun.fengwk.kkstudio.harness.builtin.port.TurnResolver;
import fun.fengwk.kkstudio.harness.builtin.port.store.ModelRequestSpec;

import java.util.Objects;

/**
 * Resolved 请求与 candidate branch 事实的机械一致性校验（Harness 边界）。
 *
 * <p>冻结模型必须匹配 candidate 的可选 Builtin 覆盖。仅压缩子 Thread 的自有回合可接受 resolver 授权的回退，且原选择必须匹配覆盖，
 * 实际选择必须匹配冻结请求和最近助手模型。授权、目录和预算仍由 resolver 核验。
 */
public final class ResolvedRequestValidator {

  private ResolvedRequestValidator() {}

  public static void validate(
      ThreadState thread, EntryPath candidatePath, TurnResolver.Resolved resolved) {
    Objects.requireNonNull(thread, "thread");
    Objects.requireNonNull(candidatePath, "candidatePath");
    Objects.requireNonNull(resolved, "resolved");
    TurnStartPayload start =
        (TurnStartPayload)
            candidatePath
                .openTurnStart()
                .orElseThrow(
                    () ->
                        new IllegalStateException(
                            "a normal turn candidate must contain an open TURN_START"))
                .payload();
    ModelRequestSpec spec = resolved.spec();
    TurnResolver.CompactionFallback fallback = resolved.compactionFallback();
    if (fallback == null) {
      validateOverride(candidatePath.baseSettings(), spec.model().modelRef(), spec.variant().id());
      return;
    }
    if (thread.kind() != ThreadKind.COMPACTION
        || !thread.id().equals(start.ownerThreadId())
        || (start.reason() != TurnStartReason.COMPACTION_BRANCH_INPUT
            && start.reason() != TurnStartReason.COMPACTION_BRANCH_CONTINUATION)) {
      throw new IllegalStateException(
          "compaction fallback requires an owned compaction branch turn");
    }
    validateOverride(
        start.settings(), fallback.original().modelRef(), fallback.original().variant());
    ModelSelection actual = fallback.selected();
    if (!spec.model().modelRef().equals(actual.modelRef())
        || !spec.variant().id().equals(actual.variant())) {
      throw new IllegalStateException("compaction fallback does not match the resolved request");
    }
    ModelSelection previous =
        TurnResolver.CompactionFallback.latestAssistantSelection(candidatePath);
    if (previous == null
        || !actual.modelRef().equals(previous.modelRef())
        || (previous.variant() != null && !actual.variant().equals(previous.variant()))) {
      throw new IllegalStateException(
          "compaction fallback does not match the latest assistant model");
    }
  }

  private static void validateOverride(BranchSettings settings, Long modelRef, String variant) {
    if (settings.execution() == null) {
      return;
    }
    BuiltinExecution.Selection expected = BuiltinExecution.parse(settings.execution());
    if (!modelRef.equals(expected.modelId())) {
      throw new IllegalStateException(
          "resolved request model "
              + modelRef
              + " does not match expected model "
              + expected.modelId());
    }
    if (expected.variant() != null && !expected.variant().equals(variant)) {
      throw new IllegalStateException(
          "resolved request variant "
              + variant
              + " does not match expected variant "
              + expected.variant());
    }
  }
}
