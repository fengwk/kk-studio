package fun.fengwk.kkstudio.harness.model.provider;

import static org.junit.jupiter.api.Assertions.assertSame;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.model.ModelUsage;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

/** 验证 ProviderStreamHandler 的唯一成功终态入口 onComplete 完整交付 ProviderCompletion。 */
class ProviderStreamHandlerTest {

  /** 意图：成功终态只有一个入口，必须原样交付完整 ProviderCompletion，不丢失响应信息。 */
  @Test
  void completionHandlerReceivesFullCompletion() {
    ProviderCompletion completion = new ProviderCompletion(sampleResponse());
    AtomicReference<ProviderCompletion> captured = new AtomicReference<>();
    ProviderStreamHandler handler =
        new ProviderStreamHandler() {
          @Override
          public void onEvent(ProviderStreamEvent event) {}

          @Override
          public void onComplete(ProviderCompletion value) {
            captured.set(value);
          }

          @Override
          public void onError(ProviderException error) {}
        };

    handler.onComplete(completion);

    assertSame(completion, captured.get());
    assertSame(completion.response(), captured.get().response());
  }

  private static ProviderResponse sampleResponse() {
    return new ProviderResponse(
        "ok",
        "",
        List.of(),
        GenerationStopReason.COMPLETE,
        new ModelUsage(1, 1, 0, 0, Map.of(), 0L, 2L),
        "req-1",
        null);
  }
}
