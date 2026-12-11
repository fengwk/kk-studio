package fun.fengwk.kkstudio.ide.http;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.ide.gateway.IdeGatewayOrigins;

class IdeGatewayOriginsTest {

  @Test
  void validatesHttpsAgainstRegistrableDomain() {
    IdeGatewayOrigins origins = new IdeGatewayOrigins("HTTPS://ide.example.com:443");

    assertEquals("https://ide.example.com", origins.configuredOrigin());
    assertEquals(
        "https://ide.example.com", origins.ideOrigin(request("https", "studio.example.com", 443)));
    assertNull(origins.ideOrigin(request("https", "ide.example.com", 443)));
    assertNull(origins.ideOrigin(request("https", "studio.other.test", 443)));
    assertNull(origins.ideOrigin(request("http", "studio.example.com", 80)));
  }

  @Test
  void respectsPrivatePublicSuffixBoundaries() {
    IdeGatewayOrigins tenantOrigins = new IdeGatewayOrigins("https://ide.tenant.github.io");
    assertEquals(
        "https://ide.tenant.github.io",
        tenantOrigins.ideOrigin(request("https", "studio.tenant.github.io", 443)));
    assertNull(
        new IdeGatewayOrigins("https://ide.github.io")
            .ideOrigin(request("https", "studio.github.io", 443)));

    IdeGatewayOrigins ukOrigins = new IdeGatewayOrigins("https://ide.company.co.uk");
    assertEquals(
        "https://ide.company.co.uk",
        ukOrigins.ideOrigin(request("https", "studio.company.co.uk", 443)));
    assertNull(
        new IdeGatewayOrigins("https://ide.company.co.uk")
            .ideOrigin(request("https", "studio.other.co.uk", 443)));
  }

  @Test
  void allowsLanHttpOnlyOnSameHostAtDifferentPort() {
    IdeGatewayOrigins origins = new IdeGatewayOrigins("http://192.168.1.10:8081");

    assertEquals(
        "http://192.168.1.10:8081", origins.ideOrigin(request("http", "192.168.1.10", 8080)));
    assertNull(origins.ideOrigin(request("http", "192.168.1.10", 8081)));
    assertNull(origins.ideOrigin(request("http", "192.168.1.11", 8080)));
    assertNull(
        new IdeGatewayOrigins("http://studio.example.com:8081")
            .ideOrigin(request("http", "studio.example.com", 8080)));
    assertEquals(
        "http://studio.local:8081",
        new IdeGatewayOrigins("http://studio.local:8081")
            .ideOrigin(request("http", "studio.local", 8080)));
  }

  @Test
  void rejectsMalformedOrUnconfiguredOrigin() {
    for (String configured :
        new String[] {
          null,
          "",
          "https://user@ide.example.com",
          "https://ide.example.com/path",
          "https://ide.example.com?x=1",
          "ftp://ide.example.com",
          "https://ide.example.com:"
        }) {
      assertNull(new IdeGatewayOrigins(configured).configuredOrigin(), configured);
    }
  }

  @Test
  void staticBaseIsAbsentWhenPackagingManifestIsAbsent() {
    assertNull(new IdeGatewayOrigins("http://127.0.0.1:8081").staticBase());
  }

  @Test
  void requestOriginUsesServletEffectiveAuthorityNotRawForwardedHeaders() {
    HttpServletRequest request = request("https", "studio.example.com", 8443);
    when(request.getHeader("X-Forwarded-Host")).thenReturn("attacker.example");
    when(request.getHeader("X-Forwarded-Proto")).thenReturn("http");

    assertEquals("https://studio.example.com:8443", IdeGatewayOrigins.requestOrigin(request));
  }

  private static HttpServletRequest request(String scheme, String host, int port) {
    HttpServletRequest request = mock(HttpServletRequest.class);
    when(request.getScheme()).thenReturn(scheme);
    when(request.getServerName()).thenReturn(host);
    when(request.getServerPort()).thenReturn(port);
    return request;
  }
}
