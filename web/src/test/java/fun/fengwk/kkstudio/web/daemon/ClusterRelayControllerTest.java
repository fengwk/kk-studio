package fun.fengwk.kkstudio.web.daemon;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import fun.fengwk.kkstudio.platform.cluster.ClusterInternalAuthenticationException;
import fun.fengwk.kkstudio.platform.cluster.HmacClusterInternalAuthentication;
import fun.fengwk.kkstudio.platform.cluster.RelayGrants;
import fun.fengwk.kkstudio.platform.daemon.protocol.RelayRtcSignal;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayConnections;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayTickets;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayTickets.Daemon;
import fun.fengwk.kkstudio.platform.settings.SystemSettingsSnapshot;

import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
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
    controller =
        new ClusterRelayController(
            localAuthentication, mock(RelayTarget.class), mock(SystemSettingsSnapshot.class));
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

  @Test
  void rtcUpgradeFlagMustBeCoveredByTheRelaySignature() {
    var request = request(signedHeaders(REMOTE_NODE, LOCAL_NODE, false));
    request.setQueryString(QUERY + RelayNodeClient.RTC_QUERY_SUFFIX);

    assertThrows(
        ClusterInternalAuthenticationException.class,
        () -> relay(request, new MockHttpServletResponse()));
  }

  @Test
  void answerReturnsOnlyToTheAdmittedHopFromTheCurrentTargetOnce() {
    var connections = mock(RelayConnections.class);
    var grants = mock(RelayGrants.class);
    var target = new RelayTarget(connections, grants, null, Clock.systemUTC());
    String ref = RelayTickets.encode(new byte[32]);
    var daemon = new Daemon(ENVIRONMENT, INSTANCE, GENERATION, ref);
    var otherGeneration = new Daemon(ENVIRONMENT, INSTANCE, REMOTE_NODE, ref);
    var admission =
        new RelayTarget.Open(
            ref,
            ref,
            daemon,
            RelayTickets.Operation.FILE,
            System.currentTimeMillis() + 30_000,
            null,
            null,
            null,
            null,
            null);
    var offer = RelayRtcSignal.newBuilder().setTicketRef(ref).setOffer("offer").build();
    var answer = RelayRtcSignal.newBuilder().setTicketRef(ref).setAnswer("answer").build();
    when(grants.isCurrent(daemon)).thenReturn(true);
    when(connections.signal(daemon, offer)).thenReturn(true);
    var received = new ArrayList<String>();

    target.offerRtc(admission, offer.getOffer(), received::add);
    verify(connections).signal(daemon, offer);
    target.answerRtc(otherGeneration, answer);
    when(grants.isCurrent(daemon)).thenReturn(false);
    target.answerRtc(daemon, answer);
    assertEquals(List.of(), received);
    when(grants.isCurrent(daemon)).thenReturn(true);
    target.answerRtc(daemon, answer);
    target.answerRtc(daemon, answer);
    assertEquals(List.of("answer"), received);

    target.offerRtc(admission, offer.getOffer(), received::add);
    target.cancelRtc(admission);
    target.answerRtc(daemon, answer);
    assertEquals(List.of("answer"), received);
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
