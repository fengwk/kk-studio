package fun.fengwk.kkstudio.platform.orchestration.relay;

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
import fun.fengwk.kkstudio.mux.MuxSession;
import fun.fengwk.kkstudio.mux.MuxStream;
import fun.fengwk.kkstudio.platform.cluster.ClusterOwnerRoute;
import fun.fengwk.kkstudio.platform.daemon.protocol.EndToEndOpen;
import fun.fengwk.kkstudio.platform.daemon.protocol.FileOpen;
import fun.fengwk.kkstudio.platform.daemon.protocol.FileReply;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayTypes;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayTypes.BrowserSource;
import fun.fengwk.kkstudio.platform.environment.registry.EnvironmentOwnerRoutes;
import fun.fengwk.kkstudio.platform.settings.StudioNoiseKeys;
import fun.fengwk.kkstudio.platform.storage.service.StorageUploadService;
import fun.fengwk.kkstudio.platform.storage.service.StorageUploadService.StagedUpload;
import fun.fengwk.kkstudio.platform.temp.TempUploadReceipt.Reference;

import java.io.ByteArrayInputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

class TempArchiveTransferTest {
  @Test
  void readsPublishedFileWithGrantBackedEndToEndOpen() throws Exception {
    UUID actor = UUID.randomUUID();
    UUID space = UUID.randomUUID();
    UUID environment = UUID.randomUUID();
    UUID receiptId = UUID.randomUUID();
    UUID entryId = UUID.randomUUID();
    byte[] content = "archive attachment".getBytes(StandardCharsets.UTF_8);
    String sha256 = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content));
    Reference source =
        new Reference(
            entryId,
            environment,
            "/workspace",
            "entry",
            "archive.txt",
            "text/plain",
            content.length,
            sha256,
            Instant.now());
    String daemonPublicKey = RelayTypes.encodePublicKey(new byte[32]);
    var grant =
        new FileGrants.Result(environment, UUID.randomUUID().toString(), daemonPublicKey, null);
    FileGrants fileGrants = mock(FileGrants.class);
    when(fileGrants.issueSource(
            eq(actor),
            any(UUID.class),
            eq(space),
            any(String.class),
            any(FileGrants.Request.class)))
        .thenReturn(grant);
    RelayTarget local = mock(RelayTarget.class);
    EnvironmentOwnerRoutes nodes = mock(EnvironmentOwnerRoutes.class);
    when(nodes.route(new EnvironmentId(environment)))
        .thenReturn(Optional.of(ClusterOwnerRoute.local(UUID.randomUUID())));
    StudioNoiseKeys keys = mock(StudioNoiseKeys.class);
    when(keys.publicKey()).thenReturn(new byte[32]);
    PrivateKey privateKey = mock(PrivateKey.class);
    when(keys.privateKey()).thenReturn(privateKey);
    ScheduledExecutorService timers = mock(ScheduledExecutorService.class);
    when(timers.schedule(any(Runnable.class), eq(3L), eq(TimeUnit.MINUTES)))
        .thenReturn(mock(ScheduledFuture.class));

    MuxStream carrierStream = mock(MuxStream.class);
    RelayTarget.AdmissionResult carrier = new RelayTarget.AdmissionResult(carrierStream, null);
    when(local.openAcknowledged(any(RelayTarget.RelayAdmission.class))).thenReturn(carrier);
    MuxSession session = mock(MuxSession.class);
    MuxStream file = mock(MuxStream.class);
    when(session.open(eq("file"), eq(2), any(byte[].class))).thenReturn(file);
    when(file.awaitAcknowledgment())
        .thenReturn(
            FileReply.newBuilder()
                .setStatus("READ")
                .setSize(content.length)
                .setSha256(sha256)
                .build()
                .toByteArray());
    when(file.output()).thenReturn(mock(OutputStream.class));
    when(file.input()).thenReturn(new ByteArrayInputStream(content));
    StorageUploadService uploads = mock(StorageUploadService.class);
    StagedUpload staged =
        new StagedUpload(
            UUID.randomUUID(),
            UUID.randomUUID(),
            "archive.txt",
            "text/plain",
            content.length,
            sha256);
    when(uploads.stageTemp(
            source.filename(),
            source.mediaType(),
            source.sizeBytes(),
            source.sha256(),
            file.input()))
        .thenReturn(staged);

    try (MockedStatic<MuxSession> sessions = mockStatic(MuxSession.class)) {
      sessions
          .when(
              () ->
                  MuxSession.initiateNoise(
                      eq(carrier), eq(privateKey), any(byte[].class), any(byte[].class)))
          .thenReturn(session);
      TempArchiveTransfer transfer =
          new TempArchiveTransfer(
              fileGrants, local, mock(RelayNodeClient.class), nodes, keys, timers, uploads);

      StagedUpload result = transfer.stage(actor, space, receiptId, source);

      assertEquals(staged, result);
      ArgumentCaptor<FileGrants.Request> grantRequest =
          ArgumentCaptor.forClass(FileGrants.Request.class);
      ArgumentCaptor<UUID> holder = ArgumentCaptor.forClass(UUID.class);
      verify(fileGrants)
          .issueSource(
              eq(actor), holder.capture(), eq(space), any(String.class), grantRequest.capture());
      assertEquals(receiptId, grantRequest.getValue().receiptId());
      // A concurrent Studio stream may own the shared connection grant, so the key is what admits.
      ArgumentCaptor<RelayTarget.RelayAdmission> admission =
          ArgumentCaptor.forClass(RelayTarget.RelayAdmission.class);
      verify(local).openAcknowledged(admission.capture());
      assertNull(admission.getValue().sourceUserId());
      assertEquals(environment, admission.getValue().sourceEnvironmentId());
      assertEquals(RelayTypes.encodePublicKey(new byte[32]), admission.getValue().sourceKey());
      ArgumentCaptor<byte[]> openParameters = ArgumentCaptor.forClass(byte[].class);
      verify(session).open(eq("file"), eq(2), openParameters.capture());
      EndToEndOpen open = EndToEndOpen.parseFrom(openParameters.getValue());
      assertEquals(holder.getValue().toString(), open.getReference());
      assertEquals("read", FileOpen.parseFrom(open.getParams()).getMode());
      ArgumentCaptor<byte[]> authPayload = ArgumentCaptor.forClass(byte[].class);
      sessions.verify(
          () ->
              MuxSession.initiateNoise(
                  eq(carrier), eq(privateKey), any(byte[].class), authPayload.capture()));
      assertEquals(0, authPayload.getValue().length);
      verify(timers).schedule(any(Runnable.class), eq(3L), eq(TimeUnit.MINUTES));
      verify(uploads)
          .stageTemp(
              source.filename(),
              source.mediaType(),
              source.sizeBytes(),
              source.sha256(),
              file.input());
      verify(fileGrants).holderDisconnected(new BrowserSource(actor, holder.getValue()), null);
    }
  }
}
