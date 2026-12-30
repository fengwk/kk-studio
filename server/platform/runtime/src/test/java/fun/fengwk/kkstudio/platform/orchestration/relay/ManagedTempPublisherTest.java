package fun.fengwk.kkstudio.platform.orchestration.relay;

import static fun.fengwk.kkstudio.platform.orchestration.OrchestrationTestIds.nextId;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.MockedStatic;

import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.mux.MuxMessages;
import fun.fengwk.kkstudio.mux.MuxSession;
import fun.fengwk.kkstudio.mux.MuxStream;
import fun.fengwk.kkstudio.platform.cluster.ClusterOwnerRoute;
import fun.fengwk.kkstudio.platform.daemon.protocol.EndToEndOpen;
import fun.fengwk.kkstudio.platform.daemon.protocol.FileOpen;
import fun.fengwk.kkstudio.platform.daemon.protocol.FileReply;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayTypes;
import fun.fengwk.kkstudio.platform.environment.registry.EnvironmentOwnerRoutes;
import fun.fengwk.kkstudio.platform.orchestration.TempRelayAuthorization;
import fun.fengwk.kkstudio.platform.settings.StudioNoiseKeys;
import fun.fengwk.kkstudio.platform.temp.ExecutionTempPublisher.Publication;
import fun.fengwk.kkstudio.platform.temp.TempExecutionTarget;
import fun.fengwk.kkstudio.platform.temp.TempUploadReceipt.Reference;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

class ManagedTempPublisherTest {
  @Test
  void streamsContentToManagedTempUsingExecutionPlacementAndHostReceipt() throws Exception {
    Long environment = nextId();
    Long actor = nextId();
    Long space = nextId();
    Long sessionId = nextId();
    UUID entryId = UUID.randomUUID();
    Long receiptId = nextId();
    Long rootThreadId = nextId();
    TempExecutionTarget execution =
        new TempExecutionTarget(actor, space, sessionId, rootThreadId, environment, "/work");
    byte[] content = "actual managed Temp content".getBytes(StandardCharsets.UTF_8);

    FileGrants fileGrants = mock(FileGrants.class);
    String daemonPublicKey = RelayTypes.encodePublicKey(new byte[32]);
    when(fileGrants.issueSource(
            eq(actor),
            any(UUID.class),
            eq(space),
            any(String.class),
            any(FileGrants.Request.class)))
        .thenReturn(
            new FileGrants.Result(
                environment, UUID.randomUUID().toString(), daemonPublicKey, null));
    RelayTarget local = mock(RelayTarget.class);
    EnvironmentOwnerRoutes nodes = mock(EnvironmentOwnerRoutes.class);
    when(nodes.route(new EnvironmentId(environment)))
        .thenReturn(Optional.of(ClusterOwnerRoute.local(UUID.randomUUID())));
    StudioNoiseKeys keys = mock(StudioNoiseKeys.class);
    when(keys.publicKey()).thenReturn(new byte[32]);
    when(keys.privateKey()).thenReturn(mock(PrivateKey.class));
    ScheduledExecutorService timers = mock(ScheduledExecutorService.class);
    when(timers.schedule(any(Runnable.class), eq(3L), eq(TimeUnit.MINUTES)))
        .thenReturn(mock(ScheduledFuture.class));

    MuxStream outerStream = mock(MuxStream.class);
    RelayTarget.AdmissionResult carrier = new RelayTarget.AdmissionResult(outerStream, null);
    when(local.openAcknowledged(any(RelayTarget.RelayAdmission.class))).thenReturn(carrier);

    MuxSession session = mock(MuxSession.class);
    MuxStream file = mock(MuxStream.class);
    when(session.open(eq("file"), eq(2), any(byte[].class))).thenReturn(file);
    when(file.awaitAcknowledgment())
        .thenReturn(FileReply.newBuilder().setStatus("SEND").build().toByteArray());
    OutputStream body = mock(OutputStream.class);
    when(file.output()).thenReturn(body);
    ByteArrayOutputStream encodedReceipt = new ByteArrayOutputStream();
    MuxMessages.write(
        encodedReceipt,
        FileReply.newBuilder().setStatus("COMPLETE").setReceiptId(receiptId).build().toByteArray(),
        4096);
    when(file.input()).thenReturn(new ByteArrayInputStream(encodedReceipt.toByteArray()));

    try (MockedStatic<MuxSession> sessions = mockStatic(MuxSession.class)) {
      sessions
          .when(
              () ->
                  MuxSession.initiateNoise(
                      eq(carrier), any(PrivateKey.class), any(byte[].class), any(byte[].class)))
          .thenReturn(session);

      String sha256 =
          HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content));
      var authorization = mock(TempRelayAuthorization.class);
      when(authorization.authorizeRead(actor, space, receiptId))
          .thenReturn(
              new Reference(
                  entryId,
                  environment,
                  "/work",
                  ".kk-studio/temp/" + environment + "/" + entryId + "/result.bin",
                  "result.bin",
                  "application/octet-stream",
                  content.length,
                  sha256));
      ManagedTempPublisher publisher =
          new ManagedTempPublisher(
              fileGrants, local, mock(RelayNodeClient.class), nodes, keys, timers, authorization);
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
      ArgumentCaptor<FileGrants.Request> grantRequest =
          ArgumentCaptor.forClass(FileGrants.Request.class);
      ArgumentCaptor<UUID> holder = ArgumentCaptor.forClass(UUID.class);
      verify(fileGrants)
          .issueSource(
              eq(actor), holder.capture(), eq(space), any(String.class), grantRequest.capture());
      assertEquals(sessionId, grantRequest.getValue().sessionId());
      assertEquals(rootThreadId, grantRequest.getValue().threadId());
      assertEquals("/work", grantRequest.getValue().cwd());
      ArgumentCaptor<byte[]> fileParams = ArgumentCaptor.forClass(byte[].class);
      verify(session).open(eq("file"), eq(2), fileParams.capture());
      EndToEndOpen open = EndToEndOpen.parseFrom(fileParams.getValue());
      assertEquals(grantRequest.getValue().operationId().toString(), open.getReference());
      FileOpen upload = FileOpen.parseFrom(open.getParams());
      assertEquals("upload", upload.getMode());
      assertEquals("result.bin", upload.getName());
      assertEquals(content.length, upload.getSize());
      assertEquals(sha256, upload.getSha256());
      assertEquals("application/octet-stream", upload.getMediaType());
      ArgumentCaptor<RelayTarget.RelayAdmission> admission =
          ArgumentCaptor.forClass(RelayTarget.RelayAdmission.class);
      verify(local).openAcknowledged(admission.capture());
      assertEquals(environment, admission.getValue().environmentId());
      assertNull(admission.getValue().sourceUserId());
      assertEquals(environment, admission.getValue().sourceEnvironmentId());
      assertEquals(RelayTypes.encodePublicKey(keys.publicKey()), admission.getValue().sourceKey());
      verify(fileGrants)
          .holderDisconnected(new RelayTypes.BrowserSource(actor, holder.getValue()), null);
    }
  }
}
