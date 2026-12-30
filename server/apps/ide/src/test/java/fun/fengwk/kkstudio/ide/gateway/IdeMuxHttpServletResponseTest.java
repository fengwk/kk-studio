package fun.fengwk.kkstudio.ide.gateway;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import jakarta.servlet.WriteListener;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;

class IdeMuxHttpServletResponseTest {
  @Test
  void streamsOutputAndCommitsOnlySafeHeaders() throws Exception {
    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    IdeMuxHttpServletResponse response = new IdeMuxHttpServletResponse(new DataOutputStream(bytes));
    response.setStatus(202);
    response.addHeader("X-Value", "one");
    response.addHeader("x-value", "two");
    response.setHeader("X-Replace", "old");
    response.addHeader("X-REPLACE", "older");
    response.setHeader("x-replace", "new");
    response.addIntHeader("X-Count", 7);
    response.setIntHeader("X-Count", 8);
    response.addDateHeader("X-Date", 0);
    response.setDateHeader("X-Date-Set", 0);
    response.setContentType("text/plain; charset=UTF-8");
    response.setContentLength(12);
    response.setContentLengthLong(12);
    Cookie cookie = new Cookie("session", "value");
    cookie.setPath("/");
    cookie.setMaxAge(30);
    cookie.setSecure(true);
    cookie.setHttpOnly(true);
    response.addCookie(cookie);
    response.setHeader("Connection", "close");
    response.setHeader("Content-Length", "999");
    assertThrows(
        UnsupportedOperationException.class,
        () ->
            response
                .getOutputStream()
                .setWriteListener(
                    new WriteListener() {
                      @Override
                      public void onWritePossible() {}

                      @Override
                      public void onError(Throwable failure) {}
                    }));
    assertTrue(response.getOutputStream().isReady());
    response.getOutputStream().write('B');
    response.getOutputStream().write("body".getBytes(StandardCharsets.UTF_8));
    assertThrows(IllegalStateException.class, response::getWriter);
    assertTrue(response.isCommitted());
    response.setStatus(500);
    response.setHeader("After-commit", "ignored");
    response.finish();

    DataInputStream input = new DataInputStream(new ByteArrayInputStream(bytes.toByteArray()));
    IdeMuxHttpProtocol.Response metadata = IdeMuxHttpProtocol.readResponse(input);
    assertEquals(202, metadata.status());
    assertEquals(List.of("one", "two"), metadata.headers().get("X-Value"));
    assertEquals(List.of("one", "two"), response.getHeaders("X-VALUE"));
    assertTrue(response.getHeaderNames().contains("X-Value"));
    assertFalse(metadata.headers().containsKey("x-value"));
    assertEquals(List.of("new"), response.getHeaders("X-Replace"));
    assertEquals(List.of("new"), metadata.headers().get("x-replace"));
    assertEquals(List.of("8"), metadata.headers().get("X-Count"));
    assertEquals(List.of("Thu, 1 Jan 1970 00:00:00 GMT"), metadata.headers().get("X-Date"));
    assertEquals(
        List.of("session=value; Path=/; Max-Age=30; Secure; HttpOnly"),
        metadata.headers().get("Set-Cookie"));
    assertFalse(metadata.headers().containsKey("Connection"));
    assertFalse(metadata.headers().containsKey("Content-Length"));
    assertEquals("Bbody", new String(input.readAllBytes(), StandardCharsets.UTF_8));
    assertThrows(IllegalStateException.class, response::resetBuffer);
    assertThrows(IllegalStateException.class, response::reset);
  }

  @Test
  void writerUsesContentTypeCharsetAndErrorsRedirectsAndResetCommitMetadata() throws Exception {
    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    IdeMuxHttpServletResponse response = new IdeMuxHttpServletResponse(new DataOutputStream(bytes));
    assertEquals(200, response.getStatus());
    assertEquals("ISO-8859-1", response.getCharacterEncoding());
    assertEquals(0, response.getBufferSize());
    assertNull(response.getLocale());
    response.setContentType("text/plain; charset=\"UTF-8\"");
    assertEquals("UTF-8", response.getCharacterEncoding());
    assertEquals("text/plain; charset=\"UTF-8\"", response.getContentType());
    response.setHeader("X-Discard", "value");
    response.resetBuffer();
    response.reset();
    response.setContentType(null);
    assertEquals(200, response.getStatus());
    assertFalse(response.containsHeader("X-Discard"));
    assertNull(response.getContentType());
    response.getWriter().write("é");
    assertThrows(IllegalStateException.class, response::getOutputStream);
    response.setContentType("text/ignored; charset=US-ASCII");
    assertEquals("UTF-8", response.getCharacterEncoding());
    response.flushBuffer();
    assertTrue(response.isCommitted());
    response.finish();

    DataInputStream input = new DataInputStream(new ByteArrayInputStream(bytes.toByteArray()));
    IdeMuxHttpProtocol.Response metadata = IdeMuxHttpProtocol.readResponse(input);
    assertEquals(200, metadata.status());
    assertFalse(metadata.headers().containsKey("X-Discard"));
    assertEquals("é", new String(input.readAllBytes(), StandardCharsets.UTF_8));
  }

  @Test
  void sendErrorAndRedirectWriteExpectedStatusAndLocation() throws Exception {
    ByteArrayOutputStream errorBytes = new ByteArrayOutputStream();
    IdeMuxHttpServletResponse error =
        new IdeMuxHttpServletResponse(new DataOutputStream(errorBytes));
    error.sendError(401, "not included in the wire response");
    assertEquals(
        401,
        IdeMuxHttpProtocol.readResponse(
                new DataInputStream(new ByteArrayInputStream(errorBytes.toByteArray())))
            .status());

    ByteArrayOutputStream redirectBytes = new ByteArrayOutputStream();
    IdeMuxHttpServletResponse redirect =
        new IdeMuxHttpServletResponse(new DataOutputStream(redirectBytes));
    redirect.sendRedirect("/next");
    IdeMuxHttpProtocol.Response metadata =
        IdeMuxHttpProtocol.readResponse(
            new DataInputStream(new ByteArrayInputStream(redirectBytes.toByteArray())));
    assertEquals(302, metadata.status());
    assertEquals(List.of("/next"), metadata.headers().get("Location"));
  }
}
