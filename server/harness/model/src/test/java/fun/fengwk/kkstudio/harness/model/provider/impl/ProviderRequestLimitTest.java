package fun.fengwk.kkstudio.harness.model.provider.impl;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import fun.fengwk.kkstudio.harness.model.ModelDescriptor;
import fun.fengwk.kkstudio.harness.model.ModelInputModality;
import fun.fengwk.kkstudio.harness.model.ModelVariant;
import fun.fengwk.kkstudio.harness.model.cache.PromptCacheRetention;
import fun.fengwk.kkstudio.harness.model.cache.ProviderCacheControl;
import fun.fengwk.kkstudio.harness.model.provider.ModelCallTimeoutPolicy;
import fun.fengwk.kkstudio.harness.model.provider.ProviderContentBlock;
import fun.fengwk.kkstudio.harness.model.provider.ProviderDescriptor;
import fun.fengwk.kkstudio.harness.model.provider.ProviderErrorKind;
import fun.fengwk.kkstudio.harness.model.provider.ProviderImageBlock;
import fun.fengwk.kkstudio.harness.model.provider.ProviderMessage;
import fun.fengwk.kkstudio.harness.model.provider.ProviderMessageRole;
import fun.fengwk.kkstudio.harness.model.provider.ProviderRequest;
import fun.fengwk.kkstudio.harness.model.provider.ProviderType;
import fun.fengwk.kkstudio.harness.model.provider.impl.factory.SseModelProviderFactory;

import java.time.Duration;
import java.util.Collections;
import java.util.List;
import java.util.Set;

/** 钉住已知官方端点限制在发送前拒绝超限请求且不触达 transport。 */
class ProviderRequestLimitTest {

  private enum Protocol {
    OPENAI_CHAT("openai-chat", "gpt-4o", ProviderType.OPENAI, "https://api.openai.com/v1", 1501),
    ANTHROPIC(
        "anthropic",
        "claude-3-5-sonnet",
        ProviderType.ANTHROPIC,
        "https://api.anthropic.com/v1",
        101);

    private final String label;
    private final String wireModelId;
    private final ProviderType providerType;
    private final String officialEndpoint;
    private final int overLimitImages;

    Protocol(
        String label,
        String wireModelId,
        ProviderType providerType,
        String officialEndpoint,
        int overLimitImages) {
      this.label = label;
      this.wireModelId = wireModelId;
      this.providerType = providerType;
      this.officialEndpoint = officialEndpoint;
      this.overLimitImages = overLimitImages;
    }
  }

  @ParameterizedTest(name = "{0} 超出官方端点图片数量上限时不发送")
  @EnumSource(Protocol.class)
  void rejectsRequestsOverAKnownEndpointLimitBeforeSending(Protocol protocol) {
    ScriptedSseTransport transport = ScriptedSseTransport.events();

    ProviderDescriptor official =
        new ProviderDescriptor(
            protocol.label,
            protocol.providerType,
            protocol.officialEndpoint,
            new ModelCallTimeoutPolicy(Duration.ofSeconds(30), Duration.ofSeconds(10)));
    List<ProviderContentBlock> contents =
        Collections.nCopies(
            protocol.overLimitImages,
            new ProviderImageBlock("image/png", "data:image/png;base64,AQIDBA=="));
    ProviderRequest request =
        new ProviderRequest(
            new ModelDescriptor(
                protocol.label,
                protocol.wireModelId,
                protocol.wireModelId,
                Set.of(ModelInputModality.TEXT, ModelInputModality.IMAGE),
                true,
                false,
                false,
                false),
            new ModelVariant("default", null, PromptCacheRetention.SHORT, null),
            1024,
            "Limit test system instruction.",
            List.of(new ProviderMessage(ProviderMessageRole.USER, contents)),
            List.of(),
            ProviderCacheControl.none());
    RecordingStreamHandler handler = new RecordingStreamHandler();

    new SseModelProviderFactory(transport)
        .create(official, "sk-limit-test").stream(request, handler);

    assertEquals(1, handler.errors().size(), protocol.toString());
    assertEquals(
        ProviderErrorKind.MEDIA_LIMIT, handler.errors().get(0).kind(), protocol.toString());
    assertTrue(transport.requests().isEmpty(), "超限请求不得触发 transport");
  }
}
