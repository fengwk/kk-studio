package fun.fengwk.kkstudio.harness.model.provider.impl.anthropic;

import fun.fengwk.kkstudio.harness.model.provider.ProviderEndpoint;

import java.net.URI;

/** Anthropic Messages 端点路径幂等拼接。 */
final class AnthropicEndpoints {

  private AnthropicEndpoints() {}

  /** 校验基础地址并按 {@code /v1/messages} 或 {@code /messages} 规则幂等拼接。 */
  static URI resolveMessagesUri(String endpoint) {
    URI base = ProviderEndpoint.parse(endpoint);
    String rawPath = base.getRawPath();
    if (rawPath.endsWith("/messages")) {
      return base;
    }
    String suffix = rawPath.endsWith("/v1") ? "/messages" : "/v1/messages";
    return URI.create(base + suffix);
  }
}
