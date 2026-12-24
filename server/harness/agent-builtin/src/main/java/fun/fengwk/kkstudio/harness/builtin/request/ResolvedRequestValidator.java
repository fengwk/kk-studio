package fun.fengwk.kkstudio.harness.builtin.request;

import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.api.entry.TurnStartReason;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.EntryPath;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.builtin.port.BuiltinExecution;
import fun.fengwk.kkstudio.harness.builtin.port.TurnResolver;
import fun.fengwk.kkstudio.harness.builtin.port.store.ModelRequestSpec;
import fun.fengwk.kkstudio.harness.model.FrozenModelIdentity;

import java.util.Objects;

/**
 * Resolved 请求与 candidate branch 事实的机械一致性校验（Harness 边界）。
 *
 * <p>可直接对照 candidate {@link EntryPath} 最新 {@link BranchSettings} 的字段只有可选的 Builtin 模型覆盖。 YOLO 不进入
 * spec，也不参与校验。
 *
 * <p>正常 turn 的 candidate path 末尾不得是 COMPACTION TURN_START：压缩 turn 只能解析为 {@link
 * TurnResolver.CompactionResolved} 并在隔离的 child Runtime Thread 内执行，绝不在父 Thread 直接调用模型。任何不一致都是
 * Resolver 契约 / 编程错误：抛清晰的 {@link IllegalStateException}。
 */
public final class ResolvedRequestValidator {

  private ResolvedRequestValidator() {}

  public static void validate(EntryPath candidatePath, TurnResolver.Resolved resolved) {
    Objects.requireNonNull(candidatePath, "candidatePath");
    Objects.requireNonNull(resolved, "resolved");
    ModelRequestSpec spec = resolved.spec();
    BranchSettings settings = candidatePath.baseSettings();
    Entry head = candidatePath.head();
    if (head.payload() instanceof TurnStartPayload start
        && start.reason() == TurnStartReason.COMPACTION) {
      throw new IllegalStateException("a normal turn must not carry a COMPACTION TURN_START");
    }
    if (settings.execution() != null) {
      BuiltinExecution.Selection expected = BuiltinExecution.parse(settings.execution());
      TurnIdentity identity = executionIdentity(candidatePath);
      String expectedModel =
          new FrozenModelIdentity(identity.agent().ownerId(), expected.modelId()).encode();
      if (!spec.model().modelName().equals(expectedModel)) {
        throw new IllegalStateException(
            "resolved request model "
                + spec.model().modelName()
                + " does not match expected model "
                + expectedModel);
      }
      if (expected.variant() != null && !spec.variant().id().equals(expected.variant())) {
        throw new IllegalStateException(
            "resolved request variant "
                + spec.variant().id()
                + " does not match expected variant "
                + expected.variant());
      }
    }
  }

  private static TurnIdentity executionIdentity(EntryPath candidatePath) {
    TurnStartPayload start =
        candidatePath
            .openTurnStart()
            .map(Entry::payload)
            .filter(TurnStartPayload.class::isInstance)
            .map(TurnStartPayload.class::cast)
            .orElseThrow(() -> new IllegalStateException("candidate path has no open TURN_START"));
    if (start.identity() == null) {
      throw new IllegalStateException("candidate TURN_START has no execution identity");
    }
    return start.identity();
  }
}
