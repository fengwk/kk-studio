package fun.fengwk.kkstudio.web.daemon;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import fun.fengwk.kkstudio.platform.cluster.ClusterInternalAuthenticationException;
import fun.fengwk.kkstudio.platform.cluster.HmacClusterInternalAuthentication;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayConnections;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayTickets;

import java.time.Clock;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

class ClusterRelayControllerTest {
  private static final UUID LOCAL_NODE = UUID.fromString("bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb");
  private static final UUID REMOTE_NODE = UUID.fromString("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa");
  private static final UUID ENVIRONMENT = UUID.fromString("11111111-1111-1111-1111-111111111111");
  private static final UUID GENERATION = UUID.fromString("22222222-2222-2222-2222-222222222222");
  private static final UUID INSTANCE = UUID.fromString("33333333-3333-3333-3333-333333333333");
  private static final String SECRET = "test-cluster-secret-0123456789abcdef";
  private static final String RESULT_HEADER = "X-KK-Relay-Result";
  private static final String NOT_OWNER = "NOT_OWNER";
  private static final String QUERY = "metadata=";
  private static final String PATH =
      "/internal/relay/"
          + ENVIRONMENT
          + "/"
          + GENERATION
          + "/"
          + INSTANCE
          + "/"
          + RelayTickets.encode(new byte[32]);

  private HmacClusterInternalAuthentication localAuthentication;
  private HmacClusterInternalAuthentication remoteAuthentication;
  private ClusterRelayController controller;

  @BeforeEach
  void setUp() {
    Clock clock = Clock.systemUTC();
    localAuthentication =
        new HmacClusterInternalAuthentication(
            SECRET, LOCAL_NODE, clock, Duration.ofSeconds(30), 1024);
    remoteAuthentication =
        new HmacClusterInternalAuthentication(
            SECRET, REMOTE_NODE, clock, Duration.ofSeconds(30), 1024);
    controller = new ClusterRelayController(localAuthentication, new RelayConnections());
  }

  @Test
  void signedMissingLocalTargetReturnsNotOwnerMarker() throws Exception {
    MockHttpServletResponse response = invoke(REMOTE_NODE, LOCAL_NODE, false);

    assertEquals(409, response.getStatus());
    assertEquals(NOT_OWNER, response.getHeader(RESULT_HEADER));
  }

  @Test
  void correctlySignedWrongNodeRouteReturnsNotOwner() throws Exception {
    MockHttpServletResponse response = invoke(REMOTE_NODE, REMOTE_NODE, false);

    assertEquals(409, response.getStatus());
    assertEquals(NOT_OWNER, response.getHeader(RESULT_HEADER));
  }

  @Test
  void tamperedSignatureDoesNotReturnNotOwner() {
    MockHttpServletRequest request = request(signedHeaders(REMOTE_NODE, LOCAL_NODE, true));
    MockHttpServletResponse response = new MockHttpServletResponse();

    assertThrows(ClusterInternalAuthenticationException.class, () -> relay(request, response));
    assertNotEquals(409, response.getStatus());
    assertNull(response.getHeader(RESULT_HEADER));
  }

  private MockHttpServletResponse invoke(UUID signer, UUID target, boolean tamper)
      throws Exception {
    MockHttpServletRequest request = request(signedHeaders(signer, target, tamper));
    MockHttpServletResponse response = new MockHttpServletResponse();
    relay(request, response);
    return response;
  }

  private Map<String, String> signedHeaders(UUID signer, UUID target, boolean tamper) {
    HmacClusterInternalAuthentication signerAuthentication =
        signer.equals(LOCAL_NODE) ? localAuthentication : remoteAuthentication;
    Map<String, String> headers =
        new HashMap<>(signerAuthentication.sign("GET", PATH + "?" + QUERY, target));
    if (tamper) {
      headers.put(
          HmacClusterInternalAuthentication.HEADER_SIGNATURE,
          headers.get(HmacClusterInternalAuthentication.HEADER_SIGNATURE) + "tampered");
    }
    return headers;
  }

  private MockHttpServletRequest request(Map<String, String> headers) {
    MockHttpServletRequest request = new MockHttpServletRequest("GET", PATH);
    request.setQueryString(QUERY);
    request.addHeader("Upgrade", "websocket");
    request.addHeader("Connection", "Upgrade");
    headers.forEach(request::addHeader);
    return request;
  }

  private void relay(MockHttpServletRequest request, MockHttpServletResponse response)
      throws Exception {
    controller.relay(
        ENVIRONMENT.toString(),
        GENERATION.toString(),
        INSTANCE.toString(),
        RelayTickets.encode(new byte[32]),
        request,
        response);
  }
}
