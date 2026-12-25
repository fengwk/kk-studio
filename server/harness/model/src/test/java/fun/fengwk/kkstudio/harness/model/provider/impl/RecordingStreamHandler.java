package fun.fengwk.kkstudio.harness.model.provider.impl;

import fun.fengwk.kkstudio.harness.model.provider.ProviderCompletion;
import fun.fengwk.kkstudio.harness.model.provider.ProviderException;
import fun.fengwk.kkstudio.harness.model.provider.ProviderProtocolEvent;
import fun.fengwk.kkstudio.harness.model.provider.ProviderStreamEvent;
import fun.fengwk.kkstudio.harness.model.provider.ProviderStreamHandler;

import java.util.ArrayList;
import java.util.List;

/** 按到达顺序记录全部流回调；回调都在调用线程上顺序发生，因此不加锁。 */
public final class RecordingStreamHandler implements ProviderStreamHandler {

  private final List<ProviderStreamEvent> events = new ArrayList<>();
  private final List<ProviderProtocolEvent> protocolEvents = new ArrayList<>();
  private final List<ProviderCompletion> completions = new ArrayList<>();
  private final List<ProviderException> errors = new ArrayList<>();

  @Override
  public void onEvent(ProviderStreamEvent event) {
    events.add(event);
  }

  @Override
  public void onProtocolEvent(ProviderProtocolEvent event) {
    protocolEvents.add(event);
  }

  @Override
  public void onComplete(ProviderCompletion completion) {
    completions.add(completion);
  }

  @Override
  public void onError(ProviderException error) {
    errors.add(error);
  }

  /** 规范化增量事件，按到达顺序。 */
  public List<ProviderStreamEvent> events() {
    return events;
  }

  /** 厂商原生协议事件，按到达顺序。 */
  public List<ProviderProtocolEvent> protocolEvents() {
    return protocolEvents;
  }

  /** 成功完成回调，按到达顺序。 */
  public List<ProviderCompletion> completions() {
    return completions;
  }

  /** 错误终止回调，按到达顺序。 */
  public List<ProviderException> errors() {
    return errors;
  }
}
