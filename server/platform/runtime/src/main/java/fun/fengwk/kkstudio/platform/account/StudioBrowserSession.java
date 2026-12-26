package fun.fengwk.kkstudio.platform.account;

import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;

import java.time.Duration;

public final class StudioBrowserSession {
  public static final String COOKIE = "studio_session";
  public static final String SECURE_COOKIE = "__Host-studio_session";
  public static final String PRINCIPAL_ATTRIBUTE = "studioPrincipal";
  public static final Duration SESSION_TTL = Duration.ofDays(30);

  private StudioBrowserSession() {}

  public static String cookieName(HttpServletRequest request) {
    return request.isSecure() ? SECURE_COOKIE : COOKIE;
  }

  public static String token(HttpServletRequest request) {
    Cookie[] cookies = request.getCookies();
    if (cookies == null) {
      return null;
    }
    String name = cookieName(request);
    String token = null;
    boolean found = false;
    for (Cookie cookie : cookies) {
      if (name.equals(cookie.getName())) {
        if (found) {
          return null;
        }
        found = true;
        token = cookie.getValue();
      }
    }
    return token;
  }
}
