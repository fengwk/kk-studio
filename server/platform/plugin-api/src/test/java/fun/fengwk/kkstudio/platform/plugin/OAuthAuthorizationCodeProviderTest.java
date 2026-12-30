package fun.fengwk.kkstudio.platform.plugin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.common.json.JsonValues;
import fun.fengwk.kkstudio.platform.plugin.support.OAuthAuthorizationCodeProvider;
import fun.fengwk.kkstudio.platform.plugin.support.PluginHttpClient;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.net.URI;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;

class OAuthAuthorizationCodeProviderTest {

  private static final Instant NOW = Instant.parse("2030-01-01T00:00:00Z");
  private static final URI CALLBACK =
      URI.create("https://studio.example.invalid/plugin-auth/demo/callback");
  private static final URI TOKEN = URI.create("https://provider.example.invalid/token");
  // RFC 7636 Appendix B interoperability vector (not a live credential).
  private static final String VERIFIER = "dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk";
  private final PluginHttpClient transport = mock(PluginHttpClient.class);
  private final OAuthAuthorizationCodeProvider provider =
      new OAuthAuthorizationCodeProvider(
          URI.create("https://provider.example.invalid/authorize"),
          TOKEN,
          CALLBACK,
          "fixture-client",
          null,
          List.of("read", "offline_access"),
          transport,
          Clock.fixed(NOW, ZoneOffset.UTC));

  @Test
  void sendsCodeAndRefreshOnlyToFixedTokenEndpoint() throws Exception {
    String login = provider.startLogin(null, "fixture-state", VERIFIER);
    assertTrue(login.contains("code_challenge=E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM"));
    assertTrue(login.contains("code_challenge_method=S256"));
    assertTrue(login.contains("state=fixture-state"));
    assertFalse(login.contains(VERIFIER));
    when(transport.send(any(), any()))
        .thenAnswer(
            invocation -> {
              HttpRequest request = invocation.getArgument(0);
              assertEquals(TOKEN, request.uri());
              assertEquals("POST", request.method());
              String body = body(request);
              if (body.contains("grant_type=authorization_code")) {
                assertTrue(body.contains("code=fixture%2Bcode"));
                assertTrue(body.contains("code_verifier=" + VERIFIER));
                assertTrue(
                    body.contains(
                        "redirect_uri=https%3A%2F%2Fstudio.example.invalid%2Fplugin-auth%2Fdemo%2Fcallback"));
                return response(
                    "{\"access_token\":\"access-one\",\"refresh_token\":\"refresh-one\",\"token_type\":\"Bearer\",\"expires_in\":120}");
              }
              assertTrue(body.contains("grant_type=refresh_token"));
              assertTrue(body.contains("refresh_token=refresh-one"));
              assertFalse(body.contains("code_verifier="));
              return response(
                  "{\"access_token\":\"access-two\",\"token_type\":\"Bearer\",\"expires_in\":120}");
            });
    String url = CALLBACK + "?state=fixture-state&code=fixture%2Bcode";
    assertEquals("fixture-state", provider.validateCallback(null, url));
    var material = provider.completeLogin(null, url, VERIFIER);
    assertEquals(NOW.plusSeconds(120), material.expiresAt());
    assertEquals(NOW.plusSeconds(60), material.nextRefreshAt());
    var refreshed =
        provider.refresh(
            new PluginCredentialSnapshot(
                UUID.randomUUID(),
                "demo",
                material.kind(),
                null,
                material.expiresAt(),
                0,
                material.payloadJson()));
    assertEquals(
        "access-two", JsonValues.readTree(refreshed.payloadJson()).path("access_token").asString());
    assertEquals(
        "refresh-one",
        JsonValues.readTree(refreshed.payloadJson()).path("refresh_token").asString());
  }

  @Test
  void wrongTargetDuplicateStateAndAuthorizationDenialDoNotSend() {
    for (String url :
        List.of(
            "https://other.example.invalid?state=fixture&code=synthetic",
            CALLBACK + "?state=fixture&st%61te=duplicate&code=synthetic",
            CALLBACK + "?state=fixture&code=synthetic#error")) {
      assertThrows(
          IllegalArgumentException.class, () -> provider.completeLogin(null, url, VERIFIER));
    }
    assertThrows(
        PluginAuthRejectedException.class,
        () ->
            provider.completeLogin(
                null, CALLBACK + "?state=fixture&error=access_denied", VERIFIER));
    verifyNoInteractions(transport);
  }

  @Test
  void lostTokenResponseDoesNotBecomeAnAuthenticationRejectionOrRetry() throws Exception {
    when(transport.send(any(), any())).thenThrow(new EOFException("synthetic receipt lost"));
    assertThrows(
        IllegalStateException.class,
        () -> provider.completeLogin(null, CALLBACK + "?state=fixture&code=synthetic", VERIFIER));
    verify(transport).send(any(), any());
  }

  private static PluginHttpClient.Response response(String value) {
    return new PluginHttpClient.Response(
        200,
        HttpHeaders.of(Map.of(), (key, header) -> true),
        new ByteArrayInputStream(value.getBytes(StandardCharsets.UTF_8)));
  }

  private static String body(HttpRequest request) throws Exception {
    var result = new CompletableFuture<String>();
    var bytes = new ByteArrayOutputStream();
    request
        .bodyPublisher()
        .orElseThrow()
        .subscribe(
            new Flow.Subscriber<ByteBuffer>() {
              @Override
              public void onSubscribe(Flow.Subscription subscription) {
                subscription.request(Long.MAX_VALUE);
              }

              @Override
              public void onNext(ByteBuffer item) {
                byte[] chunk = new byte[item.remaining()];
                item.get(chunk);
                bytes.writeBytes(chunk);
              }

              @Override
              public void onError(Throwable error) {
                result.completeExceptionally(error);
              }

              @Override
              public void onComplete() {
                result.complete(bytes.toString(StandardCharsets.UTF_8));
              }
            });
    return result.get(5, TimeUnit.SECONDS);
  }
}
