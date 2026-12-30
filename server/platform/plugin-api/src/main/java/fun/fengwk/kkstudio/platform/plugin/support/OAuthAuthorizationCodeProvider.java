package fun.fengwk.kkstudio.platform.plugin.support;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;

import fun.fengwk.kkstudio.common.json.JsonValues;
import fun.fengwk.kkstudio.platform.plugin.AuthProvider;
import fun.fengwk.kkstudio.platform.plugin.PluginAuthRejectedException;
import fun.fengwk.kkstudio.platform.plugin.PluginCredentialKind;
import fun.fengwk.kkstudio.platform.plugin.PluginCredentialMaterial;
import fun.fengwk.kkstudio.platform.plugin.PluginCredentialRefresher;
import fun.fengwk.kkstudio.platform.plugin.PluginCredentialSnapshot;
import fun.fengwk.kkstudio.platform.plugin.PluginRenewalNotSentException;

import java.io.IOException;
import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.net.http.HttpRequest;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;

/** OAuth 2.0 code + PKCE (S256) with fixed endpoints and the platform-managed transport. */
public final class OAuthAuthorizationCodeProvider
    implements AuthProvider, PluginCredentialRefresher {

  private static final Duration TIMEOUT = Duration.ofSeconds(15);
  private static final int RESPONSE_LIMIT = PluginCredentialMaterial.MAX_PAYLOAD_UTF8_BYTES;
  private final URI authorizationEndpoint;
  private final URI tokenEndpoint;
  private final URI callbackUri;
  private final String clientId;
  private final String clientAuthorization;
  private final String scope;
  private final PluginHttpClient transport;
  private final Clock clock;

  /** A null client secret means a public client. Confidential clients use client_secret_basic. */
  public OAuthAuthorizationCodeProvider(
      URI authorizationEndpoint,
      URI tokenEndpoint,
      URI callbackUri,
      String clientId,
      String clientSecret,
      List<String> scopes,
      PluginHttpClient transport,
      Clock clock) {
    this.authorizationEndpoint = endpoint(authorizationEndpoint);
    this.tokenEndpoint = endpoint(tokenEndpoint);
    this.callbackUri = endpoint(callbackUri);
    this.clientId = Objects.requireNonNull(clientId, "clientId");
    this.clientAuthorization =
        clientSecret == null
            ? null
            : "Basic "
                + Base64.getEncoder()
                    .encodeToString(
                        (encode(clientId) + ":" + encode(clientSecret))
                            .getBytes(StandardCharsets.UTF_8));
    this.scope = String.join(" ", scopes);
    this.transport = Objects.requireNonNull(transport, "transport");
    this.clock = Objects.requireNonNull(clock, "clock");
  }

  private static URI endpoint(URI uri) {
    if (uri == null
        || !"https".equals(uri.getScheme())
        || uri.getHost() == null
        || uri.getRawUserInfo() != null
        || uri.getRawQuery() != null
        || uri.getRawFragment() != null) {
      throw new IllegalArgumentException("OAuth endpoints must be fixed HTTPS URLs");
    }
    return uri;
  }

  @Override
  public URI callbackUri() {
    return callbackUri;
  }

  @Override
  public String startLogin(String region, String state, String verifier) {
    return authorizationEndpoint.toASCIIString()
        + "?"
        + form(
            Map.of(
                "response_type",
                "code",
                "client_id",
                clientId,
                "redirect_uri",
                callbackUri.toASCIIString(),
                "scope",
                scope,
                "state",
                state,
                "code_challenge",
                challenge(verifier),
                "code_challenge_method",
                "S256"));
  }

  @Override
  public String validateCallback(String region, String callbackUrl) {
    return callback(callbackUrl).get("state");
  }

  @Override
  public PluginCredentialMaterial completeLogin(
      String region, String callbackUrl, String verifier) {
    Map<String, String> result = callback(callbackUrl);
    if (result.containsKey("error")) {
      throw new PluginAuthRejectedException("OAuth authorization was rejected", null);
    }
    return exchange(
        Map.of(
            "grant_type",
            "authorization_code",
            "code",
            result.get("code"),
            "redirect_uri",
            callbackUri.toASCIIString(),
            "code_verifier",
            verifier),
        region,
        null);
  }

  @Override
  public PluginCredentialMaterial refresh(PluginCredentialSnapshot current) {
    String token = JsonValues.readTree(current.payloadJson()).path("refresh_token").asString(null);
    if (token == null || token.isBlank()) {
      throw new PluginAuthRejectedException("OAuth refresh token is missing", null);
    }
    return exchange(
        Map.of("grant_type", "refresh_token", "refresh_token", token), current.region(), token);
  }

  private Map<String, String> callback(String value) {
    try {
      int query = value.indexOf('?');
      if (query < 0
          || !callbackUri.toASCIIString().equals(value.substring(0, query))
          || value.indexOf('#') >= 0) {
        throw invalidCallback();
      }
      Map<String, String> params = new HashMap<>();
      for (String part : value.substring(query + 1).split("&", -1)) {
        int separator = part.indexOf('=');
        if (separator <= 0
            || params.putIfAbsent(
                    decode(part.substring(0, separator)), decode(part.substring(separator + 1)))
                != null) {
          throw invalidCallback();
        }
      }
      if (params.getOrDefault("state", "").isBlank()
          || params.containsKey("code") == params.containsKey("error")
          || params.getOrDefault(params.containsKey("code") ? "code" : "error", "").isBlank()) {
        throw invalidCallback();
      }
      return params;
    } catch (IllegalArgumentException error) {
      throw invalidCallback();
    }
  }

  private PluginCredentialMaterial exchange(
      Map<String, String> params, String region, String priorRefresh) {
    Map<String, String> fields = new HashMap<>(params);
    HttpRequest.Builder request =
        HttpRequest.newBuilder(tokenEndpoint)
            .timeout(TIMEOUT)
            .header("Content-Type", "application/x-www-form-urlencoded")
            .header("Accept", "application/json");
    if (clientAuthorization == null) {
      fields.put("client_id", clientId);
    } else {
      request.header("Authorization", clientAuthorization);
    }
    try {
      var response =
          transport.send(
              request.POST(HttpRequest.BodyPublishers.ofString(form(fields))).build(), TIMEOUT);
      try (var body = response.body()) {
        byte[] bytes = body.readNBytes(RESPONSE_LIMIT + 1);
        if (bytes.length > RESPONSE_LIMIT) {
          throw new IllegalStateException("OAuth response is too large");
        }
        JsonNode json = JsonValues.readTree(new String(bytes, StandardCharsets.UTF_8));
        if (response.statusCode() == 400 && "invalid_grant".equals(json.path("error").asString())) {
          throw new PluginAuthRejectedException("OAuth grant was rejected", null);
        }
        String access = json.path("access_token").asString(null);
        if (response.statusCode() != 200
            || access == null
            || access.isBlank()
            || !"Bearer".equalsIgnoreCase(json.path("token_type").asString())) {
          throw new IllegalStateException("OAuth token response is unusable");
        }
        String refresh = json.path("refresh_token").asString(priorRefresh);
        if (refresh != null && refresh.isBlank()) {
          throw new IllegalStateException("OAuth refresh token is unusable");
        }
        JsonNode lifetime = json.path("expires_in");
        long seconds = lifetime.asLong(-1);
        if (!lifetime.isMissingNode()
            && (!lifetime.isIntegralNumber() || !lifetime.canConvertToLong() || seconds <= 0)) {
          throw new IllegalStateException("OAuth token lifetime is unusable");
        }
        Instant now = clock.instant();
        Instant expiry = seconds > 0 ? now.plusSeconds(seconds) : null;
        Instant next =
            expiry != null && refresh != null
                ? expiry.minusSeconds(Math.min(60, seconds / 2))
                : null;
        var payload = JsonNodeFactory.instance.objectNode().put("access_token", access);
        if (refresh != null) {
          payload.put("refresh_token", refresh);
        }
        return new PluginCredentialMaterial(
            PluginCredentialKind.INTERACTIVE, region, expiry, next, payload.toString());
      }
    } catch (PluginHttpClient.RequestNotSentException error) {
      throw new PluginRenewalNotSentException("OAuth request not sent", null);
    } catch (InterruptedException error) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("OAuth request was interrupted");
    } catch (IOException error) {
      throw new IllegalStateException("OAuth response could not be received");
    } catch (RuntimeException error) {
      if (error instanceof PluginAuthRejectedException rejection) {
        throw rejection;
      }
      // Parsing exceptions can contain remote response text. Never attach them as a cause.
      throw new IllegalStateException("OAuth exchange did not produce a usable receipt");
    }
  }

  private static IllegalArgumentException invalidCallback() {
    return new IllegalArgumentException("invalid OAuth callback");
  }

  private static String challenge(String verifier) {
    try {
      return Base64.getUrlEncoder()
          .withoutPadding()
          .encodeToString(
              MessageDigest.getInstance("SHA-256")
                  .digest(verifier.getBytes(StandardCharsets.US_ASCII)));
    } catch (NoSuchAlgorithmException error) {
      throw new IllegalStateException("SHA-256 is unavailable", error);
    }
  }

  private static String form(Map<String, String> fields) {
    return fields.entrySet().stream()
        .map(e -> encode(e.getKey()) + "=" + encode(e.getValue()))
        .collect(Collectors.joining("&"));
  }

  private static String encode(String value) {
    return URLEncoder.encode(value, StandardCharsets.UTF_8);
  }

  private static String decode(String value) {
    return URLDecoder.decode(value, StandardCharsets.UTF_8);
  }
}
