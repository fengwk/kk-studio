package fun.fengwk.kkstudio.harness.model.provider.impl.openai.responses;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

import java.net.URI;

/** 验证 OpenAI Responses 端点路径拼接与原样保留规则。 */
class OpenAiResponsesEndpointsTest {

  @Test
  void appendsResponsesPathAndPreservesIpv6PortAndEscapedPath() {
    assertEquals(
        URI.create("https://api.openai.com/v1/responses"),
        OpenAiResponsesEndpoints.resolveResponsesUri("https://api.openai.com/v1"));
    assertEquals(
        URI.create("https://api.openai.com/v1/responses"),
        OpenAiResponsesEndpoints.resolveResponsesUri("https://api.openai.com/v1/"));
    assertEquals(
        URI.create("https://api.openai.com/responses"),
        OpenAiResponsesEndpoints.resolveResponsesUri("https://api.openai.com"));
    assertEquals(
        URI.create("https://api.openai.com/responses"),
        OpenAiResponsesEndpoints.resolveResponsesUri("https://api.openai.com/"));
    assertEquals(
        URI.create("http://localhost:8080/custom/prefix/responses"),
        OpenAiResponsesEndpoints.resolveResponsesUri("http://localhost:8080/custom/prefix/"));
    assertEquals(
        URI.create("http://[::1]:8080/v1/responses"),
        OpenAiResponsesEndpoints.resolveResponsesUri("http://[::1]:8080/v1"));
    assertEquals(
        URI.create("http://[2001:db8::1]/responses"),
        OpenAiResponsesEndpoints.resolveResponsesUri("http://[2001:db8::1]"));
    assertEquals(
        URI.create("https://api.openai.com/base%20path/v1/responses"),
        OpenAiResponsesEndpoints.resolveResponsesUri("https://api.openai.com/base%20path/v1/"));
    assertEquals(
        URI.create("https://api.openai.com:8443/responses"),
        OpenAiResponsesEndpoints.resolveResponsesUri("https://api.openai.com:8443/"));
  }
}
