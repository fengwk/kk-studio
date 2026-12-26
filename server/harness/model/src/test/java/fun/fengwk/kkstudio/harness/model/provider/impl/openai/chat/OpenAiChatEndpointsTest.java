package fun.fengwk.kkstudio.harness.model.provider.impl.openai.chat;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

import java.net.URI;

/** 验证 OpenAI Chat Completions 端点路径拼接与原样保留规则。 */
class OpenAiChatEndpointsTest {

  @Test
  void appendsChatCompletionsPathAndStripsTrailingSlashes() {
    assertEquals(
        URI.create("https://api.openai.com/v1/chat/completions"),
        OpenAiChatEndpoints.resolveChatCompletionsUri("https://api.openai.com/v1"));
    assertEquals(
        URI.create("https://api.openai.com/v1/chat/completions"),
        OpenAiChatEndpoints.resolveChatCompletionsUri("https://api.openai.com/v1///"));
    assertEquals(
        URI.create("http://localhost:8080/chat/completions"),
        OpenAiChatEndpoints.resolveChatCompletionsUri("http://localhost:8080"));
  }

  @Test
  void preservesIpv6HostPortAndEscapedBasePath() {
    assertEquals(
        URI.create("http://[::1]:8080/v1/chat/completions"),
        OpenAiChatEndpoints.resolveChatCompletionsUri("http://[::1]:8080/v1"));
    assertEquals(
        URI.create("https://[2001:db8::1]/v1/chat/completions"),
        OpenAiChatEndpoints.resolveChatCompletionsUri("https://[2001:db8::1]/v1///"));
    assertEquals(
        URI.create("https://api.openai.com/v1%20custom/chat/completions"),
        OpenAiChatEndpoints.resolveChatCompletionsUri("https://api.openai.com/v1%20custom/"));
  }
}
