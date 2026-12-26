package fun.fengwk.kkstudio.harness.model.provider.impl.openai.responses;

import fun.fengwk.kkstudio.harness.model.provider.ProviderEndpoint;

import java.net.URI;

/** OpenAI Responses 端点路径拼接。 */
final class OpenAiResponsesEndpoints {

  private OpenAiResponsesEndpoints() {}

  /** 校验基础地址并追加 {@code /responses}。 */
  static URI resolveResponsesUri(String endpoint) {
    return URI.create(ProviderEndpoint.parse(endpoint) + "/responses");
  }
}
