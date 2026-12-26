package fun.fengwk.kkstudio.harness.model.provider.impl.anthropic;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import org.junit.jupiter.api.Test;

import java.net.URI;

/** 验证 Anthropic Messages 端点路径拼接、保真与幂等性。 */
class AnthropicEndpointsTest {

  @Test
  void resolvesStandardAndProxyPaths() {
    assertEquals(
        "https://api.anthropic.com/v1/messages",
        AnthropicEndpoints.resolveMessagesUri("https://api.anthropic.com").toString());
    assertEquals(
        "https://api.anthropic.com/v1/messages",
        AnthropicEndpoints.resolveMessagesUri("https://api.anthropic.com/").toString());
    assertEquals(
        "https://api.anthropic.com/v1/messages",
        AnthropicEndpoints.resolveMessagesUri("https://api.anthropic.com/v1").toString());
    assertEquals(
        "https://api.anthropic.com/v1/messages",
        AnthropicEndpoints.resolveMessagesUri("https://api.anthropic.com/v1/").toString());
    assertEquals(
        "https://api.anthropic.com/v1/messages",
        AnthropicEndpoints.resolveMessagesUri("https://api.anthropic.com/v1/messages/").toString());
    assertEquals(
        "https://api.anthropic.com/messages",
        AnthropicEndpoints.resolveMessagesUri("https://api.anthropic.com/messages/").toString());
    assertEquals(
        "https://proxy.example.com/anthropic/v1/messages",
        AnthropicEndpoints.resolveMessagesUri("https://proxy.example.com/anthropic/").toString());
    assertEquals(
        "https://proxy.example.com/anthropic/v1/messages",
        AnthropicEndpoints.resolveMessagesUri("https://proxy.example.com/anthropic/v1").toString());
    assertEquals(
        "https://proxy.example.com/anthropic/messages",
        AnthropicEndpoints.resolveMessagesUri("https://proxy.example.com/anthropic/messages")
            .toString());
  }

  @Test
  void preservesIpv6PortAndEscapedBasePath() {
    URI uriWithPort = AnthropicEndpoints.resolveMessagesUri("http://[::1]:8443/v1");
    assertEquals("http://[::1]:8443/v1/messages", uriWithPort.toString());
    assertEquals("[::1]:8443", uriWithPort.getRawAuthority());

    URI uriWithoutPort = AnthropicEndpoints.resolveMessagesUri("https://[2001:db8::1]/v1/");
    assertEquals("https://[2001:db8::1]/v1/messages", uriWithoutPort.toString());
    assertEquals("[2001:db8::1]", uriWithoutPort.getRawAuthority());

    URI customPort = AnthropicEndpoints.resolveMessagesUri("https://api.anthropic.com:9443/v1");
    assertEquals("https://api.anthropic.com:9443/v1/messages", customPort.toString());

    URI escaped =
        AnthropicEndpoints.resolveMessagesUri("https://api.anthropic.com/custom%20path/v1");
    assertEquals("https://api.anthropic.com/custom%20path/v1/messages", escaped.toString());
    assertEquals("/custom%20path/v1/messages", escaped.getRawPath());
    assertFalse(escaped.getRawPath().contains("%2520"));
  }

  @Test
  void resolvesIdempotentlyAcrossAllShapes() {
    String[] testCases = {
      "https://api.anthropic.com",
      "https://api.anthropic.com/",
      "https://api.anthropic.com/v1",
      "https://api.anthropic.com/v1/",
      "https://api.anthropic.com/v1/messages",
      "https://api.anthropic.com/v1/messages/",
      "https://api.anthropic.com/messages",
      "https://api.anthropic.com/messages/",
      "http://127.0.0.1:8080",
      "http://[::1]:8443/custom",
      "https://proxy.example.com/gateway/v1"
    };

    for (String testCase : testCases) {
      URI firstPass = AnthropicEndpoints.resolveMessagesUri(testCase);
      URI secondPass = AnthropicEndpoints.resolveMessagesUri(firstPass.toString());
      assertEquals(firstPass, secondPass, "resolveMessagesUri must be idempotent for: " + testCase);
    }
  }
}
