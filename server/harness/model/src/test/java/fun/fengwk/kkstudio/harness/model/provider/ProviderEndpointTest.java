package fun.fengwk.kkstudio.harness.model.provider;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import java.net.URI;

/** 验证 Provider 基础地址校验、规范化、脱敏错误与主机匹配。 */
class ProviderEndpointTest {

  @Test
  void parsesValidHttpAndHttpsEndpointsAndNormalizesSchemeAndTrailingSlashes() {
    assertEquals(
        URI.create("https://api.openai.com/v1"),
        ProviderEndpoint.parse("HTTPS://api.openai.com/v1///"));
    assertEquals(
        URI.create("http://localhost:8080/gateway"),
        ProviderEndpoint.parse("HTTP://localhost:8080/gateway/"));
    assertEquals(URI.create("https://example.com"), ProviderEndpoint.parse("https://example.com/"));
    assertEquals(URI.create("https://example.com"), ProviderEndpoint.parse("https://example.com"));
  }

  @Test
  void requiresExplicitPortsInRange() {
    assertEquals(1, ProviderEndpoint.parse("https://example.test:1/v1").getPort());
    assertEquals(65535, ProviderEndpoint.parse("https://example.test:65535/v1").getPort());
    for (String port : new String[] {"0", "65536", ""}) {
      assertThrows(
          IllegalArgumentException.class,
          () -> ProviderEndpoint.parse("https://example.test:" + port + "/v1"));
    }
  }

  @Test
  void preservesIpv6PortAndEscapedBasePath() {
    URI ipv6WithPort = ProviderEndpoint.parse("http://[::1]:8443/v1/");
    assertEquals("http://[::1]:8443/v1", ipv6WithPort.toString());
    assertEquals("[::1]:8443", ipv6WithPort.getRawAuthority());

    URI ipv6WithoutPort = ProviderEndpoint.parse("https://[2001:db8::1]/v1///");
    assertEquals("https://[2001:db8::1]/v1", ipv6WithoutPort.toString());
    assertEquals("[2001:db8::1]", ipv6WithoutPort.getRawAuthority());

    URI escaped = ProviderEndpoint.parse("https://api.openai.com/custom%20path/v1//");
    assertEquals("https://api.openai.com/custom%20path/v1", escaped.toString());
    assertEquals("/custom%20path/v1", escaped.getRawPath());
    assertFalse(escaped.getRawPath().contains("%2520"));
  }

  @Test
  void rejectsNullAndBlankEndpoints() {
    for (String blank : new String[] {null, "", "   ", "   \t\n"}) {
      IllegalArgumentException error =
          assertThrows(IllegalArgumentException.class, () -> ProviderEndpoint.parse(blank));
      assertEquals("endpoint must not be blank", error.getMessage());
      assertNull(error.getCause());
    }
  }

  @Test
  void rejectsMalformedUriSyntaxWithoutLeakingInput() {
    for (String malformed :
        new String[] {
          "://invalid_secret_path",
          ":::secret_payload:::",
          "http://[invalid-ipv6",
          "http://h /v1",
          "not a url",
          "://missing-scheme",
          "http://"
        }) {
      IllegalArgumentException error =
          assertThrows(
              IllegalArgumentException.class, () -> ProviderEndpoint.parse(malformed), malformed);
      assertEquals("endpoint is not a valid URI", error.getMessage());
      assertNull(error.getCause());
      assertFalse(error.getMessage().contains(malformed));
    }
  }

  @Test
  void rejectsNonHttpSchemesWithoutLeakingInput() {
    for (String invalid :
        new String[] {
          "api.openai.com/v1", "ftp://sensitive-credential-endpoint", "file:///tmp/test"
        }) {
      IllegalArgumentException error =
          assertThrows(
              IllegalArgumentException.class, () -> ProviderEndpoint.parse(invalid), invalid);
      assertEquals("endpoint scheme must be http or https", error.getMessage());
      assertNull(error.getCause());
      assertFalse(error.getMessage().contains("sensitive-credential-endpoint"));
    }
  }

  @Test
  void rejectsUserInfoQueryAndFragmentWithoutLeakingSensitiveParts() {
    String userInfo = "https://sensitiveUser:verySecretPassword@api.openai.com/v1?token=secretTok";
    IllegalArgumentException userInfoError =
        assertThrows(IllegalArgumentException.class, () -> ProviderEndpoint.parse(userInfo));
    assertEquals("endpoint must not contain user-info", userInfoError.getMessage());
    assertNull(userInfoError.getCause());
    assertFalse(userInfoError.getMessage().contains("sensitiveUser"));
    assertFalse(userInfoError.getMessage().contains("verySecretPassword"));
    assertFalse(userInfoError.getMessage().contains("secretTok"));

    for (String otherUserInfo : new String[] {"https://@host/v1", "http://user@:8080/path"}) {
      IllegalArgumentException error =
          assertThrows(
              IllegalArgumentException.class,
              () -> ProviderEndpoint.parse(otherUserInfo),
              otherUserInfo);
      assertEquals("endpoint must not contain user-info", error.getMessage());
      assertNull(error.getCause());
    }

    String query = "https://api.anthropic.com/v1?api_key=secret_token_123";
    IllegalArgumentException queryError =
        assertThrows(IllegalArgumentException.class, () -> ProviderEndpoint.parse(query));
    assertEquals("endpoint must not contain query", queryError.getMessage());
    assertNull(queryError.getCause());
    assertFalse(queryError.getMessage().contains("secret_token_123"));

    IllegalArgumentException emptyQueryError =
        assertThrows(
            IllegalArgumentException.class,
            () -> ProviderEndpoint.parse("https://example.com/v1?"));
    assertEquals("endpoint must not contain query", emptyQueryError.getMessage());

    String fragment = "https://api.anthropic.com/v1#secret_section";
    IllegalArgumentException fragmentError =
        assertThrows(IllegalArgumentException.class, () -> ProviderEndpoint.parse(fragment));
    assertEquals("endpoint must not contain fragment", fragmentError.getMessage());
    assertNull(fragmentError.getCause());
    assertFalse(fragmentError.getMessage().contains("secret_section"));

    IllegalArgumentException emptyFragmentError =
        assertThrows(
            IllegalArgumentException.class,
            () -> ProviderEndpoint.parse("https://example.com/v1#"));
    assertEquals("endpoint must not contain fragment", emptyFragmentError.getMessage());
  }

  @Test
  void rejectsMissingHost() {
    for (String missingHost :
        new String[] {"http:///path", "http://:8080/path", "https:///v1", "http:example.com"}) {
      IllegalArgumentException error =
          assertThrows(
              IllegalArgumentException.class,
              () -> ProviderEndpoint.parse(missingHost),
              missingHost);
      assertEquals("endpoint must contain a valid host", error.getMessage());
      assertNull(error.getCause());
    }
  }

  @Test
  void matchesHostCaseInsensitivelyAndReturnsFalseForBlankEndpoint() {
    assertFalse(ProviderEndpoint.hasHost(null, ProviderEndpoint.OPENAI_HOST));
    assertFalse(ProviderEndpoint.hasHost("", ProviderEndpoint.OPENAI_HOST));
    assertFalse(ProviderEndpoint.hasHost("   ", ProviderEndpoint.OPENAI_HOST));

    assertTrue(
        ProviderEndpoint.hasHost("HTTPS://API.OPENAI.COM:443/v1/", ProviderEndpoint.OPENAI_HOST));
    assertFalse(
        ProviderEndpoint.hasHost("https://proxy.example.com/v1", ProviderEndpoint.OPENAI_HOST));
    assertTrue(
        ProviderEndpoint.hasHost(
            "https://api.minimax.cn/anthropic",
            "api.minimaxi.com",
            "api.minimax.io",
            "api.minimax.cn"));
    assertThrows(
        IllegalArgumentException.class,
        () -> ProviderEndpoint.hasHost("not a url", ProviderEndpoint.OPENAI_HOST));
  }
}
