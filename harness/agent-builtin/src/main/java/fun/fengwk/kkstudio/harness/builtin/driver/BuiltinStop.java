package fun.fengwk.kkstudio.harness.builtin.driver;

import fun.fengwk.kkstudio.harness.api.history.AssistantAbortedPayload;
import fun.fengwk.kkstudio.harness.api.history.AssistantError;
import fun.fengwk.kkstudio.harness.api.history.AssistantErrorPayload;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.EntryPath;
import fun.fengwk.kkstudio.harness.api.history.EntryPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnEndReason;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageContent;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageRole;
import fun.fengwk.kkstudio.harness.api.session.TextMessageContent;
import fun.fengwk.kkstudio.harness.api.session.ThinkingMessageContent;
import fun.fengwk.kkstudio.harness.builtin.port.store.BuiltinStore;
import fun.fengwk.kkstudio.harness.builtin.port.store.ModelAttemptMaterialization;
import fun.fengwk.kkstudio.harness.builtin.port.store.ModelInvocation;
import fun.fengwk.kkstudio.harness.builtin.port.store.StreamCheckpoint;
import fun.fengwk.kkstudio.harness.builtin.processor.ModelAttemptFailureAppender;
import fun.fengwk.kkstudio.harness.model.ModelInvocationError;
import fun.fengwk.kkstudio.harness.model.provider.ProviderErrorKind;
import fun.fengwk.kkstudio.harness.spi.driver.DriverActivity;
import fun.fengwk.kkstudio.harness.spi.driver.DriverCommit;
import fun.fengwk.kkstudio.harness.spi.driver.DriverStopResult;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Stop 对 Builtin generation 的收敛：中断 activity 中的调用并以结果 Entry 关闭，或清理已 attached 的临时行。
 *
 * <p>与其它 Driver 方法一样在 Runtime 已开启的事务内执行；写入顺序为失败审计 -&gt; barrier Entry -&gt; terminal 行 attach -&gt;
 * 删除临时行，保证 barrier 一旦可见就已有可结算的 generation 事实。
 */
final class BuiltinStop {

  private static final String CANCELLED_MESSAGE = "Cancelled by user";

  private final BuiltinStore.PrivateModels modelWrites;

  BuiltinStop(BuiltinStore.PrivateModels modelWrites) {
    this.modelWrites = modelWrites;
  }

  DriverStopResult stop(
      EntryPath path, BuiltinState builtin, DriverCommit commit, TurnEndReason reason) {
    ModelInvocation model = builtin.model();
    if (builtin.activity() != DriverActivity.ACTIVE) {
      discardAttachedIfHead(model, path);
      return new DriverStopResult(null, List.of());
    }
    Instant now = commit.now();
    String cancellationMessage = cancellationMessage(reason);
    ModelInvocationError error =
        new ModelInvocationError(ProviderErrorKind.CANCELLED, cancellationMessage);
    UUID parentId =
        ModelAttemptFailureAppender.append(
            commit, path.root().sessionId(), path.head().id(), model);
    UUID barrierId = commit.nextId();
    commit.insertEntry(
        new Entry(
            barrierId,
            path.root().sessionId(),
            parentId,
            barrier(model.streamCheckpoint(), cancellationMessage),
            now));
    modelWrites.updateModelInvocation(model.cancel(error, now).attachResultEntry(barrierId, now));
    modelWrites.deleteModelInvocation(model.id());
    return new DriverStopResult(barrierId, List.of(model.id()));
  }

  /** Tool 阶段已 attached 的 generation 没有待停止的执行：只校验物化后删除临时行。 */
  void discardAttachedIfHead(ModelInvocation model, EntryPath path) {
    if (model.resultEntryId() == null || !model.resultEntryId().equals(path.head().id())) {
      return;
    }
    ModelAttemptMaterialization.validateAttached(model, path);
    modelWrites.deleteModelInvocation(model.id());
  }

  /** 有 partial 时以 AssistantAborted 固化已产出内容，否则写明确的取消错误。 */
  private static EntryPayload barrier(StreamCheckpoint checkpoint, String cancellationMessage) {
    if (checkpoint == null) {
      return cancellationError(cancellationMessage);
    }
    List<AgentMessageContent> contents = new ArrayList<>(2);
    if (!checkpoint.thinking().isEmpty()) {
      contents.add(new ThinkingMessageContent(checkpoint.thinking()));
    }
    if (!checkpoint.text().isEmpty()) {
      contents.add(new TextMessageContent(checkpoint.text()));
    }
    if (contents.isEmpty()) {
      return cancellationError(cancellationMessage);
    }
    return new AssistantAbortedPayload(new AgentMessage(AgentMessageRole.ASSISTANT, contents));
  }

  private static AssistantErrorPayload cancellationError(String cancellationMessage) {
    return new AssistantErrorPayload(
        new AssistantError(AssistantError.CANCELLED_CODE, cancellationMessage), null);
  }

  private static String cancellationMessage(TurnEndReason reason) {
    return reason == TurnEndReason.ACCESS_REVOKED ? "Access revoked" : CANCELLED_MESSAGE;
  }
}
