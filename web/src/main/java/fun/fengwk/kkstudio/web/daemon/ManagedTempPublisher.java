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
import fun.fengwk.kkstudio.platform.daemon.relay.RelayTickets.Daemon;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayTickets.FileIntent;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayTickets.Operation;
import fun.fengwk.kkstudio.platform.orchestration.ExecutionLookup.Execution;
import fun.fengwk.kkstudio.platform.orchestration.ExecutionTempPublisher;
import fun.fengwk.kkstudio.platform.orchestration.ExecutionTempPublisher.Publication;
import fun.fengwk.kkstudio.platform.settings.StudioNoiseKeys;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Clock;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/** Publishes execution output through the authenticated host-managed Temp file relay. */
@Component
final class ManagedTempPublisher implements ExecutionTempPublisher {
  private static final JsonMapper JSON = JsonMapper.builder().build();
  private static final SecureRandom RANDOM = new SecureRandom();
  private static final long MAX_CONTENT_BYTES = 2L << 30;
  private static final int MAX_RECEIPT_BYTES = 4096;
  private final RelayGrants grants;
  private final RelayTarget local;
  private final RelayNodeClient remote;
  private final ClusterNodeRegistry nodes;
  private final StudioNoiseKeys keys;
  private final ScheduledExecutorService timers;
  private final Clock clock;

  ManagedTempPublisher(
      RelayGrants grants,
      RelayTarget local,
      RelayNodeClient remote,
      ClusterNodeRegistry nodes,
      StudioNoiseKeys keys,
      @Qualifier("relayTimers") ScheduledExecutorService timers,
      Clock clock) {
    this.grants = grants;
    this.local = local;
    this.remote = remote;
    this.nodes = nodes;
    this.keys = keys;
    this.timers = timers;
    this.clock = clock;
  }

  @Override
  public Publication publish(
      Execution execution,
      String filename,
      InputStream content,
      long size,
      String sha256,
      String mediaType) {
    Objects.requireNonNull(execution, "execution");
    Objects.requireNonNull(filename, "filename");
    Objects.requireNonNull(content, "content");
    if (size < 0 || size > MAX_CONTENT_BYTES) {
      throw new IllegalArgumentException("Temp content size is outside the supported range");
    }
    if (sha256 == null || !sha256.matches("[0-9a-f]{64}")) {
      throw new IllegalArgumentException("sha256 must be lowercase hexadecimal");
    }
    if (mediaType == null
        || mediaType.length() > 128
        || !mediaType.matches("[a-z0-9!#$&^_.+-]+/[a-z0-9!#$&^_.+-]+")) {
      throw new IllegalArgumentException("mediaType must be a valid lowercase media type");
    }
    if (execution.session() == null) {
      throw DomainException.forbidden(
          "TEMP_RELAY_DENIED", "Temp publication requires an active Session placement");
    }
    UUID operationId = UUID.randomUUID();
    Daemon target = grants.requireReadyDaemon(execution.environment());
    var route =
        nodes
            .route(new EnvironmentId(execution.environment()))
            .orElseThrow(ManagedTempPublisher::offline);
    byte[] auth = new byte[32];
    RANDOM.nextBytes(auth);
    byte[] params =
        JSON.writeValueAsBytes(
            new RelayTarget.Open(
                ticketRef(auth),
                RelayTickets.encode(keys.publicKey()),
                target,
                Operation.FILE,
                clock.millis() + 30_000,
                execution.actor(),
                execution.space(),
                new FileIntent(operationId, execution.cwd(), execution.session(), null, null),
                null,
                null));
    try (MuxTransport carrier =
        route.local() ? local.open(target, params) : remote.open(route, target, params)) {
      if (carrier == null) {
        throw offline();
      }
      var deadline = timers.schedule(() -> RelayBridge.close(carrier), 3, TimeUnit.MINUTES);
      try {
        if (carrier instanceof RelayTarget.Opened opened
            && opened.stream().awaitAcknowledgment().length != 0) {
          throw new IOException("Invalid Temp relay acknowledgment");
        }
        try (var session =
            MuxSession.initiateNoise(
                carrier,
                keys.privateKey(),
                Base64.getUrlDecoder().decode(target.publicKey()),
                auth)) {
          session.awaitReady();
          try (var file =
              session.open(
                  "file", 2, uploadRequest(operationId, filename, size, sha256, mediaType))) {
            var admission = JSON.readTree(file.awaitAcknowledgment());
            String status = admission.path("status").asString();
            if (!"SEND".equals(status) && !"RESULT".equals(status)) {
              throw DomainException.conflict(
                  "TEMP_PUBLISH_REJECTED", "The host rejected the Temp publication");
            }
            if ("SEND".equals(status)) {
              writeContent(content, file.output(), size, sha256);
            }
            file.output().close();
            byte[] receipt = file.input().readNBytes(MAX_RECEIPT_BYTES + 1);
            if (receipt.length == 0 || receipt.length > MAX_RECEIPT_BYTES) {
              throw new IOException("Invalid Temp publication response length");
            }
            var result = JSON.readTree(receipt);
            if (!"COMPLETE".equals(result.path("status").asString())) {
              throw DomainException.conflict(
                  "TEMP_PUBLISH_UNAVAILABLE", "Studio could not register the Temp publication");
            }
            String receiptId = result.path("receiptId").asString();
            try {
              UUID entryId = UUID.fromString(receiptId);
              String cwd = execution.cwd();
              String separator =
                  cwd.endsWith("/") || (!cwd.startsWith("/") && cwd.endsWith("\\")) ? "" : "/";
              String path =
                  cwd
                      + separator
                      + ".kk-studio/temp/"
                      + execution.environment()
                      + "/"
                      + entryId
                      + "/"
                      + filename;
              return new Publication(entryId, filename, path);
            } catch (IllegalArgumentException invalidReceipt) {
              throw new IOException("Host returned an invalid Temp receipt", invalidReceipt);
            }
          }
        }
      } finally {
        deadline.cancel(false);
      }
    } catch (IOException | UncheckedIOException unavailable) {
      throw DomainException.unavailable(
          "TEMP_PUBLISH_UNAVAILABLE", "Unable to publish the host Temp attachment", unavailable);
    }
  }

  private static byte[] uploadRequest(
      UUID operationId, String filename, long size, String sha256, String mediaType) {
    return JSON.writeValueAsBytes(
        new UploadRequest("upload", operationId.toString(), filename, size, sha256, mediaType));
  }

  private static void writeContent(
      InputStream content, OutputStream output, long size, String expectedSha256)
      throws IOException {
    MessageDigest digest;
    try {
      digest = MessageDigest.getInstance("SHA-256");
    } catch (NoSuchAlgorithmException impossible) {
      throw new AssertionError(impossible);
    }
    byte[] buffer = new byte[64 * 1024];
    long remaining = size;
    while (remaining > 0) {
      int length = (int) Math.min(buffer.length, remaining);
      int count = content.read(buffer, 0, length);
      if (count < 0) {
        throw new IOException("Temp content ended before its declared size");
      }
      if (count == 0) {
        int single = content.read();
        if (single < 0) {
          throw new IOException("Temp content ended before its declared size");
        }
        buffer[0] = (byte) single;
        output.write(buffer, 0, 1);
        digest.update(buffer, 0, 1);
        remaining--;
      } else {
        output.write(buffer, 0, count);
        digest.update(buffer, 0, count);
        remaining -= count;
      }
    }
    if (content.read() != -1) {
      throw new IOException("Temp content exceeds its declared size");
    }
    if (!HexFormat.of().formatHex(digest.digest()).equals(expectedSha256)) {
      throw new IOException("Temp content does not match its declared SHA-256");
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

  private record UploadRequest(
      String mode, String operationId, String name, long size, String sha256, String mediaType) {}
}
