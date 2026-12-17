package fun.fengwk.kkstudio.web.daemon;

import com.google.protobuf.ByteString;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.mux.MuxSession;
import fun.fengwk.kkstudio.mux.MuxTransport;
import fun.fengwk.kkstudio.platform.cluster.ClusterNodeRegistry;
import fun.fengwk.kkstudio.platform.daemon.protocol.EndToEndOpen;
import fun.fengwk.kkstudio.platform.daemon.protocol.FileOpen;
import fun.fengwk.kkstudio.platform.daemon.protocol.FileReply;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayBridge;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayTypes;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayTypes.BrowserSource;
import fun.fengwk.kkstudio.platform.orchestration.TempArchiveStager;
import fun.fengwk.kkstudio.platform.settings.StudioNoiseKeys;
import fun.fengwk.kkstudio.platform.storage.service.StorageUploadService;
import fun.fengwk.kkstudio.platform.storage.service.StorageUploadService.StagedUpload;
import fun.fengwk.kkstudio.platform.storage.service.model.TempUploadReceipt.Reference;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.Base64;
import java.util.UUID;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/** Studio is the Noise peer for an archive read; bytes never pass through the browser. */
@Component
@Slf4j
final class TempArchiveTransfer implements TempArchiveStager {
  private final FileGrants fileGrants;
  private final RelayTarget local;
  private final RelayNodeClient remote;
  private final ClusterNodeRegistry nodes;
  private final StudioNoiseKeys keys;
  private final ScheduledExecutorService timers;
  private final StorageUploadService uploads;

  TempArchiveTransfer(
      FileGrants fileGrants,
      RelayTarget local,
      RelayNodeClient remote,
      ClusterNodeRegistry nodes,
      StudioNoiseKeys keys,
      @Qualifier("relayTimers") ScheduledExecutorService timers,
      StorageUploadService uploads) {
    this.fileGrants = fileGrants;
    this.local = local;
    this.remote = remote;
    this.nodes = nodes;
    this.keys = keys;
    this.timers = timers;
    this.uploads = uploads;
  }

  @Override
  public StagedUpload stage(UUID actor, UUID space, UUID receiptId, Reference source) {
    UUID operationId = UUID.randomUUID();
    String subjectKey = RelayTypes.encodePublicKey(keys.publicKey());
    BrowserSource holder = new BrowserSource(actor, operationId);
    boolean grantIssued = false;
    try {
      FileGrants.Result grant =
          fileGrants.issueSource(
              actor,
              operationId,
              space,
              subjectKey,
              new FileGrants.Request(null, operationId, null, null, null, receiptId));
      grantIssued = true;
      var route =
          nodes
              .route(new EnvironmentId(grant.environmentId()))
              .orElseThrow(TempArchiveTransfer::offline);
      var admission =
          new RelayTarget.RelayAdmission(
              grant.environmentId(), UUID.fromString(grant.daemonInstanceId()), actor, null, null);
      MuxTransport carrier;
      if (route.local()) {
        RelayTarget.AdmissionResult opened = local.openRelay(admission);
        if (opened.failure() != null) {
          throw admissionFailure(opened.failure());
        }
        if (opened.stream().awaitAcknowledgment().length != 0) {
          opened.close();
          throw new IOException("Invalid archive relay acknowledgment");
        }
        carrier = opened;
      } else {
        carrier = remote.openAdmission(route, admission);
      }
      if (carrier == null) {
        throw offline();
      }
      try (carrier) {
        var deadline = timers.schedule(() -> RelayBridge.close(carrier), 3, TimeUnit.MINUTES);
        try {
          try (var session =
              MuxSession.initiateNoise(
                  carrier,
                  keys.privateKey(),
                  Base64.getUrlDecoder().decode(grant.daemonPublicKey()),
                  new byte[0])) {
            session.awaitReady();
            FileOpen fileOpen = FileOpen.newBuilder().setMode("read").build();
            EndToEndOpen endToEndOpen =
                EndToEndOpen.newBuilder()
                    .setReference(operationId.toString())
                    .setParams(ByteString.copyFrom(fileOpen.toByteArray()))
                    .build();
            try (var file = session.open("file", 2, endToEndOpen.toByteArray())) {
              FileReply reply = FileReply.parseFrom(file.awaitAcknowledgment());
              file.output().close();
              if (!"READ".equals(reply.getStatus())) {
                throw DomainException.conflict(
                    "TEMP_ARCHIVE_UNAVAILABLE", "The host Temp attachment is unavailable");
              }
              if (!reply.hasSize()
                  || reply.getSize() != source.sizeBytes()
                  || !source.sha256().equals(reply.getSha256())) {
                throw DomainException.conflict(
                    "TEMP_CONTENT_CHANGED", "Temp bytes no longer match the publication");
              }
              return uploads.stageTemp(source, file.input());
            }
          }
        } finally {
          deadline.cancel(false);
        }
      }
    } catch (IOException | UncheckedIOException unavailable) {
      throw DomainException.unavailable(
          "TEMP_ARCHIVE_UNAVAILABLE", "Unable to read the host Temp attachment", unavailable);
    } finally {
      if (grantIssued) {
        try {
          fileGrants.holderDisconnected(holder, null);
        } catch (RuntimeException failure) {
          log.warn(
              "Could not stop renewing Temp archive grant: {}", failure.getClass().getSimpleName());
        }
      }
    }
  }

  private static DomainException admissionFailure(RelayTarget.AdmissionFailure failure) {
    return switch (failure) {
      case TARGET_CHANGED -> DomainException.conflict(
          "TARGET_CHANGED", "The target Daemon route changed");
      case TARGET_UNAVAILABLE -> offline();
      case UNAUTHORIZED -> DomainException.forbidden(
          "TEMP_RELAY_DENIED", "Temp relay is not allowed for this target");
    };
  }

  private static DomainException offline() {
    return DomainException.unavailable("ENVIRONMENT_OFFLINE", "Target Environment is offline");
  }
}
