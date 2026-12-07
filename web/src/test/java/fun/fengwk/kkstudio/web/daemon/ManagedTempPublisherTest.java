package fun.fengwk.kkstudio.web.daemon;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.MockedStatic;
import tools.jackson.databind.json.JsonMapper;

import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.mux.MuxSession;
import fun.fengwk.kkstudio.mux.MuxStream;
import fun.fengwk.kkstudio.platform.cluster.ClusterNodeRegistry;
import fun.fengwk.kkstudio.platform.cluster.ClusterOwnerRoute;
import fun.fengwk.kkstudio.platform.cluster.RelayGrants;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayTickets;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayTickets.Daemon;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayTickets.FileIntent;
import fun.fengwk.kkstudio.platform.orchestration.ExecutionLookup.Execution;
import fun.fengwk.kkstudio.platform.orchestration.ExecutionTempPublisher.Publication;
import fun.fengwk.kkstudio.platform.settings.StudioNoiseKeys;

import java.io.ByteArrayInputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.time.Clock;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

class ManagedTempPublisherTest {
  private static final JsonMapper JSON = JsonMapper.builder().build();

  @Test
  void streamsContentToManagedTempUsingExecutionPlacementAndHostReceipt() throws Exception {
    UUID environment = UUID.randomUUID();
    UUID actor = UUID.randomUUID();
    UUID space = UUID.randomUUID();
    UUID sessionId = UUID.randomUUID();
    UUID entryId = UUID.randomUUID();
    UUID instance = UUID.randomUUID();
    UUID generation = UUID.randomUUID();
    Execution execution =
        new Execution(
            UUID.randomUUID(), actor, sessionId, UUID.randomUUID(), space, environment, "/work");
    Daemon daemon =
        new Daemon(environment, instance, generation, RelayTickets.encode(new byte[32]));
    byte[] content = "actual managed Temp content".getBytes(StandardCharsets.UTF_8);

    RelayGrants grants = mock(RelayGrants.class);
    when(grants.requireReadyDaemon(environment)).thenReturn(daemon);
    RelayTarget local = mock(RelayTarget.class);
    ClusterNodeRegistry nodes = mock(ClusterNodeRegistry.class);
    when(nodes.route(new EnvironmentId(environment)))
        .thenReturn(Optional.of(ClusterOwnerRoute.local(UUID.randomUUID())));
    StudioNoiseKeys keys = mock(StudioNoiseKeys.class);
    when(keys.publicKey()).thenReturn(new byte[32]);
    when(keys.privateKey()).thenReturn(mock(PrivateKey.class));
    ScheduledExecutorService timers = mock(ScheduledExecutorService.class);
    when(timers.schedule(any(Runnable.class), eq(3L), eq(TimeUnit.MINUTES)))
        .thenReturn(mock(ScheduledFuture.class));

    MuxStream outerStream = mock(MuxStream.class);
    RelayTarget.Opened carrier = new RelayTarget.Opened(outerStream, () -> {}, null);
    when(outerStream.awaitAcknowledgment()).thenReturn(new byte[0]);
    when(local.open(eq(daemon), any(byte[].class))).thenReturn(carrier);

    MuxSession session = mock(MuxSession.class);
    MuxStream file = mock(MuxStream.class);
    when(session.open(eq("file"), eq(2), any(byte[].class))).thenReturn(file);
    when(file.awaitAcknowledgment())
        .thenReturn("{\"status\":\"SEND\"}".getBytes(StandardCharsets.UTF_8));
    OutputStream body = mock(OutputStream.class);
    when(file.output()).thenReturn(body);
    when(file.input())
        .thenReturn(
            new ByteArrayInputStream(
                ("{\"status\":\"COMPLETE\",\"receiptId\":\"" + entryId + "\"}")
                    .getBytes(StandardCharsets.UTF_8)));

    try (MockedStatic<MuxSession> sessions = mockStatic(MuxSession.class)) {
      sessions
          .when(
              () ->
                  MuxSession.initiateNoise(
                      eq(carrier), any(PrivateKey.class), any(byte[].class), any(byte[].class)))
          .thenReturn(session);

      ManagedTempPublisher publisher =
          new ManagedTempPublisher(
              grants, local, mock(RelayNodeClient.class), nodes, keys, timers, Clock.systemUTC());
      String sha256 =
          HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content));
      Publication publication =
          publisher.publish(
              execution,
              "result.bin",
              new ByteArrayInputStream(content),
              content.length,
              sha256,
              "application/octet-stream");

      assertEquals(entryId, publication.entryId());
      assertEquals("result.bin", publication.filename());
      assertEquals(
          "/work/.kk-studio/temp/" + environment + "/" + entryId + "/result.bin",
          publication.path());
      ArgumentCaptor<byte[]> streamed = ArgumentCaptor.forClass(byte[].class);
      verify(body).write(streamed.capture(), eq(0), eq(content.length));
      assertArrayEquals(content, Arrays.copyOf(streamed.getValue(), content.length));
      verify(body).close();
      ArgumentCaptor<byte[]> fileParams = ArgumentCaptor.forClass(byte[].class);
      verify(session).open(eq("file"), eq(2), fileParams.capture());
      var upload = JSON.readTree(fileParams.getValue());
      assertEquals("upload", upload.path("mode").asString());
      assertEquals("result.bin", upload.path("name").asString());
      assertEquals(content.length, upload.path("size").asLong());
      assertEquals(sha256, upload.path("sha256").asString());
      assertEquals("application/octet-stream", upload.path("mediaType").asString());
      ArgumentCaptor<byte[]> openParams = ArgumentCaptor.forClass(byte[].class);
      verify(local).open(eq(daemon), openParams.capture());
      RelayTarget.Open open = JSON.readValue(openParams.getValue(), RelayTarget.Open.class);
      assertEquals(actor, open.actor());
      assertEquals(space, open.space());
      FileIntent intent = open.file();
      assertEquals(sessionId, intent.sessionId());
      assertEquals("/work", intent.cwd());
      assertEquals("FILE", open.operation().name());
    }
  }
}
