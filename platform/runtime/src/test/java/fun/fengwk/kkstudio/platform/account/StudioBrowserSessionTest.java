package fun.fengwk.kkstudio.platform.account;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

class StudioBrowserSessionTest {
  @Test
  void usesOnlyTheCookieNameForTheRequestScheme() {
    var http = new MockHttpServletRequest();
    http.setCookies(
        new Cookie(StudioBrowserSession.COOKIE, "http-token"),
        new Cookie(StudioBrowserSession.SECURE_COOKIE, "secure-token"));
    assertEquals("http-token", StudioBrowserSession.token(http));

    var https = new MockHttpServletRequest();
    https.setSecure(true);
    https.setCookies(
        new Cookie(StudioBrowserSession.COOKIE, "http-token"),
        new Cookie(StudioBrowserSession.SECURE_COOKIE, "secure-token"));
    assertEquals("secure-token", StudioBrowserSession.token(https));
  }

  @Test
  void rejectsDuplicateCookieNamesForTheRequestScheme() {
    var http = new MockHttpServletRequest();
    http.setCookies(
        new Cookie(StudioBrowserSession.COOKIE, "tossed"),
        new Cookie(StudioBrowserSession.COOKIE, "valid"));
    assertNull(StudioBrowserSession.token(http));

    var https = new MockHttpServletRequest();
    https.setSecure(true);
    https.setCookies(
        new Cookie(StudioBrowserSession.SECURE_COOKIE, "tossed"),
        new Cookie(StudioBrowserSession.SECURE_COOKIE, "valid"));
    assertNull(StudioBrowserSession.token(https));
  }
}
