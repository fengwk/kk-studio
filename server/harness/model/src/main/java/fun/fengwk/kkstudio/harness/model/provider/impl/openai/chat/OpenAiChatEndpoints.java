package fun.fengwk.kkstudio.harness.model.provider.impl.openai.chat;

import fun.fengwk.kkstudio.harness.model.provider.ProviderEndpoint;

import java.net.URI;

/** OpenAI Chat Completions 端点路径拼接。 */
final class OpenAiChatEndpoints {

  private OpenAiChatEndpoints() {}

  /** 校验基础地址并追加 {@code /chat/completions}。 */
  static URI resolveChatCompletionsUri(String endpoint) {
    return URI.create(ProviderEndpoint.parse(endpoint) + "/chat/completions");
  }
}
