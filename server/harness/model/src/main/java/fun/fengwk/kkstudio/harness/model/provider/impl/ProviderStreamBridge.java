package fun.fengwk.kkstudio.harness.model.provider.impl;

import fun.fengwk.kkstudio.common.text.NullCharacters;
import fun.fengwk.kkstudio.harness.model.provider.ProviderCompletion;
import fun.fengwk.kkstudio.harness.model.provider.ProviderContentBlock;
import fun.fengwk.kkstudio.harness.model.provider.ProviderException;
import fun.fengwk.kkstudio.harness.model.provider.ProviderProtocolEvent;
import fun.fengwk.kkstudio.harness.model.provider.ProviderResponse;
import fun.fengwk.kkstudio.harness.model.provider.ProviderStreamEvent;
import fun.fengwk.kkstudio.harness.model.provider.ProviderStreamHandler;
import fun.fengwk.kkstudio.harness.model.provider.ProviderTextBlock;
import fun.fengwk.kkstudio.harness.model.provider.ProviderThinkingBlock;
import fun.fengwk.kkstudio.harness.model.provider.ProviderToolCall;
import fun.fengwk.kkstudio.harness.model.provider.ProviderToolCallBlock;
import fun.fengwk.kkstudio.harness.model.provider.ProviderToolCallDiagnostic;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.Consumer;

/**
 * 各协议 ModelProvider 共用的流式生命周期桥接器。
 *
 * <p>一次调用的所有回调都在同一个调用线程上顺序发生，因此本类不需要任何锁：它只收口 terminal-once（complete / error 至多一次且之后不派发任何回调）以及
 * handler 失败封口。它位于 provider 根包而非某个协议子包，因此对子包中的适配器与累积器可见 ——这是仅供模块内部复用的协议适配基础组件，不是对外扩展点，协议差异不得写进本类。
 */
public final class ProviderStreamBridge {

  private static ProviderStreamEvent sanitizeEvent(ProviderStreamEvent event) {
    if (event instanceof ProviderStreamEvent.TextDelta delta) {
      String text = NullCharacters.replace(delta.text());
      return text.equals(delta.text()) ? delta : new ProviderStreamEvent.TextDelta(text);
    }
    if (event instanceof ProviderStreamEvent.ThinkingDelta delta) {
      String text = NullCharacters.replace(delta.text());
      return text.equals(delta.text()) ? delta : new ProviderStreamEvent.ThinkingDelta(text);
    }
    if (event instanceof ProviderStreamEvent.ToolCallDelta delta) {
      String id = sanitizeNullable(delta.id());
      String name = sanitizeNullable(delta.name());
      return Objects.equals(id, delta.id()) && Objects.equals(name, delta.name())
          ? delta
          : new ProviderStreamEvent.ToolCallDelta(delta.index(), id, name, delta.argumentsJson());
    }
    return event;
  }

  private static ProviderCompletion sanitizeCompletion(ProviderCompletion completion) {
    ProviderResponse response = completion.response();
    List<ProviderContentBlock> blocks = new ArrayList<>(response.blocks().size());
    boolean changed = false;
    for (ProviderContentBlock block : response.blocks()) {
      ProviderContentBlock sanitized = sanitizeBlock(block);
      changed |= sanitized != block;
      blocks.add(sanitized);
    }
    List<ProviderToolCallDiagnostic> diagnostics =
        new ArrayList<>(response.toolCallDiagnostics().size());
    for (ProviderToolCallDiagnostic diagnostic : response.toolCallDiagnostics()) {
      ProviderToolCallDiagnostic sanitized = sanitizeDiagnostic(diagnostic);
      changed |= sanitized != diagnostic;
      diagnostics.add(sanitized);
    }
    String requestId = sanitizeNullable(response.requestId());
    String serviceTier = sanitizeNullable(response.serviceTier());
    changed |= !Objects.equals(requestId, response.requestId());
    changed |= !Objects.equals(serviceTier, response.serviceTier());
    if (!changed) {
      return completion;
    }
    return new ProviderCompletion(
        new ProviderResponse(
            blocks,
            response.stopReason(),
            response.usage(),
            requestId,
            serviceTier,
            response.rawUsageJson(),
            diagnostics,
            response.decodeDurationMillis()));
  }

  private static ProviderContentBlock sanitizeBlock(ProviderContentBlock block) {
    if (block instanceof ProviderTextBlock value) {
      String text = NullCharacters.replace(value.text());
      return text.equals(value.text())
          ? value
          : new ProviderTextBlock(text, value.providerBlockData());
    }
    if (block instanceof ProviderThinkingBlock value) {
      String thinking = NullCharacters.replace(value.thinking());
      return thinking.equals(value.thinking())
          ? value
          : new ProviderThinkingBlock(thinking, value.providerBlockData());
    }
    if (block instanceof ProviderToolCallBlock value) {
      ProviderToolCall call = sanitizeToolCall(value.toolCall());
      return call == value.toolCall()
          ? value
          : new ProviderToolCallBlock(call, value.providerBlockData());
    }
    return block;
  }

  private static ProviderToolCall sanitizeToolCall(ProviderToolCall call) {
    String id = sanitizeNullable(call.id());
    String name = sanitizeNullable(call.name());
    if (Objects.equals(id, call.id()) && Objects.equals(name, call.name())) {
      return call;
    }
    return new ProviderToolCall(id, name, call.argumentsJson(), call.historyAction());
  }

  private static ProviderToolCallDiagnostic sanitizeDiagnostic(
      ProviderToolCallDiagnostic diagnostic) {
    String id = sanitizeNullable(diagnostic.id());
    String name = sanitizeNullable(diagnostic.name());
    String message = NullCharacters.replace(diagnostic.message());
    if (Objects.equals(id, diagnostic.id())
        && Objects.equals(name, diagnostic.name())
        && message.equals(diagnostic.message())) {
      return diagnostic;
    }
    return new ProviderToolCallDiagnostic(
        diagnostic.callIndex(), id, name, diagnostic.partialArguments(), message);
  }

  private static String sanitizeNullable(String value) {
    return value == null ? null : NullCharacters.replace(value);
  }

  private final ProviderStreamHandler handler;
  private boolean terminal;
  private boolean handlerFailed;

  public ProviderStreamBridge(ProviderStreamHandler handler) {
    this.handler = Objects.requireNonNull(handler, "handler");
  }

  /** 用户 handler 是否已在回调中抛出异常。异常已封口时不得再尝试交付终态。 */
  public boolean handlerFailed() {
    return handlerFailed;
  }

  /** 已交付终态（或 handler 失败封口）：调用方应停止读取后续帧。 */
  public boolean isClosed() {
    return terminal;
  }

  /** 派发一条规范化增量；终态后静默丢弃。 */
  public void emitEvent(ProviderStreamEvent event) {
    Objects.requireNonNull(event, "event");
    if (isClosed()) {
      return;
    }
    ProviderStreamEvent sanitized = sanitizeEvent(event);
    dispatch(handler -> handler.onEvent(sanitized));
  }

  /**
   * 派发一条厂商原生协议事件：每条 transport 帧的原生回调先于它派生的 normalized 增量。原生帧是 attempt-only 观测通道，不改变 terminal
   * 状态，也不进入 durable checkpoint。
   */
  public void emitProtocolEvent(ProviderProtocolEvent event) {
    Objects.requireNonNull(event, "event");
    if (isClosed()) {
      return;
    }
    dispatch(handler -> handler.onProtocolEvent(event));
  }

  /** 交付成功终态，并把流封口为 terminal-once；重复终态与后续增量一律静默丢弃。 */
  public void emitComplete(ProviderCompletion completion) {
    Objects.requireNonNull(completion, "completion");
    if (isClosed()) {
      return;
    }
    ProviderCompletion sanitized = sanitizeCompletion(completion);
    terminal = true;
    dispatch(handler -> handler.onComplete(sanitized));
  }

  /** 交付失败终态并封口。 */
  public void emitError(ProviderException error) {
    Objects.requireNonNull(error, "error");
    if (isClosed()) {
      return;
    }
    terminal = true;
    dispatch(handler -> handler.onError(error));
  }

  /** handler 抛出的任何异常（包括 ProviderException）都先封口再继续抛出，调用方据此不重复交付终态。 */
  private void dispatch(Consumer<ProviderStreamHandler> callback) {
    try {
      callback.accept(handler);
    } catch (RuntimeException handlerFailure) {
      terminal = true;
      handlerFailed = true;
      throw handlerFailure;
    }
  }
}
