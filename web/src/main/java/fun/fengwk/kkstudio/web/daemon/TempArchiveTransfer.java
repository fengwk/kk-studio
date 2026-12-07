package fun.fengwk.kkstudio.web.daemon;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.mux.MuxSession;
import fun.fengwk.kkstudio.mux.MuxTransport;
import fun.fengwk.kkstudio.platform.cluster.ClusterNodeRegistry;
import fun.fengwk.kkstudio.platform.cluster.RelayGrants;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayBridge;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayTickets;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayTickets.FileIntent;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayTickets.Operation;
import fun.fengwk.kkstudio.platform.orchestration.TempArchiveStager;
import fun.fengwk.kkstudio.platform.settings.StudioNoiseKeys;
import fun.fengwk.kkstudio.platform.storage.service.StorageUploadService;
import fun.fengwk.kkstudio.platform.storage.service.StorageUploadService.StagedUpload;
import fun.fengwk.kkstudio.platform.storage.service.model.TempUploadReceipt.Reference;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Clock;
import java.util.Base64;
import java.util.UUID;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/** Studio is the Noise peer for an archive read; bytes never pass through the browser. */
@Component
final class TempArchiveTransfer implements TempArchiveStager {
  private static final JsonMapper JSON = JsonMapper.builder().build();
  private static final SecureRandom RANDOM = new SecureRandom();
  private final RelayGrants grants;
  private final RelayTarget local;
  private final RelayNodeClient remote;
  private final ClusterNodeRegistry nodes;
  private final StudioNoiseKeys keys;
  private final ScheduledExecutorService timers;
  private final Clock clock;
  private final StorageUploadService uploads;

  TempArchiveTransfer(
      RelayGrants grants,
      RelayTarget local,
      RelayNodeClient remote,
      ClusterNodeRegistry nodes,
      StudioNoiseKeys keys,
      @Qualifier("relayTimers") ScheduledExecutorService timers,
      Clock clock,
      StorageUploadService uploads) {
    this.grants = grants;
    this.local = local;
    this.remote = remote;
    this.nodes = nodes;
    this.keys = keys;
    this.timers = timers;
    this.clock = clock;
    this.uploads = uploads;
  }

  @Override
  public StagedUpload stage(UUID actor, UUID space, UUID receiptId, Reference source) {
    var identity = grants.requireReadyDaemon(source.environmentId());
    var route =
        nodes
            .route(new EnvironmentId(source.environmentId()))
            .orElseThrow(TempArchiveTransfer::offline);
    byte[] auth = new byte[32];
    RANDOM.nextBytes(auth);
    byte[] params =
        JSON.writeValueAsBytes(
            new RelayTarget.Open(
                ticketRef(auth),
                RelayTickets.encode(keys.publicKey()),
                identity,
                Operation.FILE,
                clock.millis() + 30_000,
                actor,
                space,
                new FileIntent(null, null, null, null, receiptId),
                null,
                null));
    try (MuxTransport carrier =
        route.local() ? local.open(identity, params) : remote.open(route, identity, params)) {
      if (carrier == null) {
        throw offline();
      }
      var deadline = timers.schedule(() -> RelayBridge.close(carrier), 3, TimeUnit.MINUTES);
      try {
        if (carrier instanceof RelayTarget.Opened opened
            && opened.stream().awaitAcknowledgment().length != 0) {
          throw new IOException("Invalid archive relay acknowledgment");
        }
        try (var session =
            MuxSession.initiateNoise(
                carrier,
                keys.privateKey(),
                Base64.getUrlDecoder().decode(identity.publicKey()),
                auth)) {
          session.awaitReady();
          try (var file =
              session.open("file", 2, "{\"mode\":\"read\"}".getBytes(StandardCharsets.UTF_8))) {
            var ack = JSON.readTree(file.awaitAcknowledgment());
            file.output().close();
            if (!"READ".equals(ack.path("status").asString())) {
              throw DomainException.conflict(
                  "TEMP_ARCHIVE_UNAVAILABLE", "The host Temp attachment is unavailable");
            }
            if (ack.path("size").asLong(-1) != source.sizeBytes()
                || !source.sha256().equals(ack.path("sha256").asString())) {
              throw DomainException.conflict(
                  "TEMP_CONTENT_CHANGED", "Temp bytes no longer match the publication");
            }
            return uploads.stageTemp(source, file.input());
          }
        }
      } finally {
        deadline.cancel(false);
      }
    } catch (IOException | UncheckedIOException unavailable) {
      throw DomainException.unavailable(
          "TEMP_ARCHIVE_UNAVAILABLE", "Unable to read the host Temp attachment", unavailable);
    }
  }

  private static String ticketRef(byte[] auth) {
    try {
      return RelayTickets.encode(MessageDigest.getInstance("SHA-256").digest(auth));
    } catch (NoSuchAlgorithmException impossible) {
      throw new AssertionError(impossible);
    }
  }

  private static DomainException offline() {
    return DomainException.unavailable("ENVIRONMENT_OFFLINE", "Target Environment is offline");
  }
}
