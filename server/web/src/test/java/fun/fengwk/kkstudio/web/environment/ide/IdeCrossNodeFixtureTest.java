package fun.fengwk.kkstudio.web.environment.ide;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import okhttp3.Response;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.context.ConfigurableApplicationContext;
import tools.jackson.databind.json.JsonMapper;

import fun.fengwk.kkstudio.ide.browser.IdeOpenIntent;
import fun.fengwk.kkstudio.web.MuxWebSocketTestClient;
import fun.fengwk.kkstudio.web.environment.ide.IdeConnectionEndedCrossNodeIntegrationTest.EventIdentity;
import fun.fengwk.kkstudio.web.environment.ide.IdeConnectionEndedCrossNodeIntegrationTest.Fixtures;
import fun.fengwk.kkstudio.web.environment.ide.IdeConnectionEndedCrossNodeIntegrationTest.Requests;
import fun.fengwk.kkstudio.web.environment.ide.IdeOwnerHandoffCrossNodeIntegrationTest.CarrierSwitch;
import fun.fengwk.kkstudio.web.environment.ide.IdeProductionChainSupport.EventChannel;
import fun.fengwk.kkstudio.web.environment.ide.IdeProductionChainSupport.IntentRevisions;
import fun.fengwk.kkstudio.web.environment.ide.IdeProductionChainSupport.IntentView;
import fun.fengwk.kkstudio.web.environment.ide.IdeProductionChainSupport.ViewRejection;

import java.io.IOException;
import java.net.ConnectException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

class IdeCrossNodeFixtureTest {
  @Test
  void closesClientAndDaemonEvenIfContextFails() {
    var context = mock(ConfigurableApplicationContext.class);
    var daemon = mock(ProductionDaemonFixture.class);
    doThrow(new IllegalStateException()).when(context).close();
    try (var client = HttpClient.newHttpClient()) {
      assertThrows(IllegalStateException.class, new Fixtures(client, context, daemon)::close);
      assertTrue(client.isTerminated());
      verify(daemon).close();
    }
  }

  @Test
  void preservesCreateDirectory() {
    String directory = "C:\\test\\\"folder\"";
    var mapper = JsonMapper.builder().build();
    var session = UUID.randomUUID();
    var claim = UUID.randomUUID();
    var view = Requests.createView("1", UUID.randomUUID(), claim, directory);
    var frame = mapper.readTree(Requests.usage(session, 1, view));
    var put =
        mapper.readTree(
            Requests.open(
                session,
                new EventIdentity(UUID.randomUUID(), UUID.randomUUID()),
                claim,
                "1",
                "create",
                directory,
                null,
                null));
    assertEquals("ide-use", frame.path("type").asText());
    assertFalse(put.has("chatSpaceId"));
    for (var action : List.of(frame.path("views").get(0), put)) {
      assertEquals("create", action.path("action").asText());
      assertEquals(directory, action.path("directory").asText());
    }
  }

  @Test
  void frozenCreateIntentPreservesDirectoryOnTheWire() throws Exception {
    String directory = "C:\\test\\\"folder\"";
    var view =
        new IntentView(
            "1", UUID.randomUUID(), UUID.randomUUID(), null, new IdeOpenIntent.Create(directory));
    var socket = mock(MuxWebSocketTestClient.class);
    try (var events = acknowledged(socket, UUID.randomUUID(), view, 1)) {
      var frame = ArgumentCaptor.forClass(String.class);
      verify(socket).sendText(frame.capture());
      var sent = JsonMapper.builder().build().readTree(frame.getValue()).path("views").get(0);
      assertEquals("create", sent.path("action").asText());
      assertEquals(directory, sent.path("directory").asText());
    }
  }

  @Test
  void refusedCarrierEndsIncomingConnection() throws Exception {
    try (var target = new Socket()) {
      target.bind(new InetSocketAddress("127.0.0.1", 0));
      var failure = new AtomicReference<Throwable>();
      try (var relay = new CarrierSwitch((InetSocketAddress) target.getLocalSocketAddress())) {
        relay.acceptor.setUncaughtExceptionHandler((thread, error) -> failure.set(error));
        try (var client = new Socket("127.0.0.1", relay.port())) {
          assertTrue(relay.acceptor.join(Duration.ofSeconds(5)));
          assertInstanceOf(ConnectException.class, failure.get().getCause());
          client.setSoTimeout(1000);
          assertEquals(-1, client.getInputStream().read());
        }
      }
    }
  }

  @Test
  void unavailableIsNotSessionRejection() {
    Response response = mock(Response.class);
    when(response.code()).thenReturn(503);
    assertThrows(AssertionError.class, () -> ViewRejection.check(response, "expired"));
    verify(response).close();
    var expired = mock(Response.class);
    when(expired.code()).thenReturn(401);
    ViewRejection.check(expired, "expired");
    verify(expired).close();
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void closeForgetsOnlyItsOwnAcknowledgement(boolean fails) throws Exception {
    var view = new IntentView("1", UUID.randomUUID(), UUID.randomUUID(), null);
    var node = UUID.randomUUID();
    var socket = mock(MuxWebSocketTestClient.class);
    if (fails) {
      doThrow(new IOException()).when(socket).close();
    }
    try (var second = acknowledged(mock(MuxWebSocketTestClient.class), node, view, 2)) {
      var first = acknowledged(socket, node, view, 1);
      assertEquals(
          1, IntentRevisions.require(first.identity, view.viewId(), view.claimId()).revision());
      if (fails) {
        assertThrows(IOException.class, first::close);
      } else {
        first.close();
      }
      assertThrows(
          AssertionError.class,
          () -> IntentRevisions.require(first.identity, view.viewId(), view.claimId()));
      assertEquals(
          2, IntentRevisions.require(second.identity, view.viewId(), view.claimId()).revision());
    }
    new EventChannel(mock(MuxWebSocketTestClient.class)).close();
  }

  private static EventChannel acknowledged(
      MuxWebSocketTestClient socket, UUID node, IntentView view, long revision) throws Exception {
    when(socket.nextText())
        .thenReturn(
            """
            {"type":"connected","eventNodeId":"%s","connectionId":"%s"}
            """
                .formatted(node, UUID.randomUUID()),
            """
            {"type":"ide-use-accepted","revision":"1","intents":[{"viewId":"%s","claimId":"%s","intentRevision":"%s"}]}
            """
                .formatted(view.viewId(), view.claimId(), revision));
    var channel = new EventChannel(socket);
    channel.awaitConnected();
    channel.registerUsage(UUID.randomUUID(), 1, List.of(view));
    return channel;
  }
}
