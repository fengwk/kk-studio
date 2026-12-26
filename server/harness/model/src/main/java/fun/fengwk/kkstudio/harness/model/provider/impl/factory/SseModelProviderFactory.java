package fun.fengwk.kkstudio.harness.model.provider.impl.factory;

import fun.fengwk.kkstudio.harness.model.provider.ModelProvider;
import fun.fengwk.kkstudio.harness.model.provider.ModelProviderFactory;
import fun.fengwk.kkstudio.harness.model.provider.ProviderDescriptor;
import fun.fengwk.kkstudio.harness.model.provider.impl.anthropic.AnthropicModelProvider;
import fun.fengwk.kkstudio.harness.model.provider.impl.gemini.GeminiModelProvider;
import fun.fengwk.kkstudio.harness.model.provider.impl.openai.chat.OpenAiChatModelProvider;
import fun.fengwk.kkstudio.harness.model.provider.impl.openai.responses.OpenAiResponsesModelProvider;
import fun.fengwk.kkstudio.harness.model.provider.impl.transport.HttpSseTransport;

import java.util.Objects;

/** 四种内置协议共用一个 SSE 传输。 */
public final class SseModelProviderFactory implements ModelProviderFactory {
  private final HttpSseTransport transport;

  public SseModelProviderFactory(HttpSseTransport transport) {
    this.transport = Objects.requireNonNull(transport, "transport");
  }

  @Override
  public ModelProvider create(ProviderDescriptor descriptor, String credential) {
    return switch (descriptor.type()) {
      case OPENAI -> new OpenAiChatModelProvider(transport, descriptor, credential);
      case OPENAI_RESPONSES -> new OpenAiResponsesModelProvider(transport, descriptor, credential);
      case ANTHROPIC -> new AnthropicModelProvider(transport, descriptor, credential);
      case GOOGLE -> new GeminiModelProvider(transport, descriptor, credential);
    };
  }
}
