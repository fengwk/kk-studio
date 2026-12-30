package fun.fengwk.kkstudio.platform.orchestration.relay;

import com.google.protobuf.ByteString;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.mux.MuxException;
import fun.fengwk.kkstudio.mux.MuxMessages;
import fun.fengwk.kkstudio.mux.MuxSession;
import fun.fengwk.kkstudio.mux.MuxTransport;
import fun.fengwk.kkstudio.platform.daemon.protocol.EndToEndOpen;
import fun.fengwk.kkstudio.platform.daemon.protocol.FileOpen;
import fun.fengwk.kkstudio.platform.daemon.protocol.FileReply;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayBridge;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayTypes;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayTypes.BrowserSource;
import fun.fengwk.kkstudio.platform.environment.registry.EnvironmentOwnerRoutes;
import fun.fengwk.kkstudio.platform.orchestration.TempRelayAuthorization;
import fun.fengwk.kkstudio.platform.settings.StudioNoiseKeys;
import fun.fengwk.kkstudio.platform.temp.ExecutionTempPublisher;
import fun.fengwk.kkstudio.platform.temp.ExecutionTempPublisher.Publication;
import fun.fengwk.kkstudio.platform.temp.TempExecutionTarget;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/** Publishes execution output through the authenticated host-managed Temp file relay. */
@Slf4j
final class ManagedTempPublisher implements ExecutionTempPublisher {
  private static final long MAX_CONTENT_BYTES = 2L << 30;
  private static final int MAX_RECEIPT_BYTES = 4096;
  private final TempRelayAuthorization authorization;
  private final FileGrants fileGrants;
  private final RelayTarget local;
  private final RelayNodeClient remote;
  private final EnvironmentOwnerRoutes nodes;
  private final StudioNoiseKeys keys;
  private final ScheduledExecutorService timers;

  ManagedTempPublisher(
      FileGrants fileGrants,
      RelayTarget local,
      RelayNodeClient remote,
      EnvironmentOwnerRoutes nodes,
      StudioNoiseKeys keys,
      @Qualifier("relayTimers") ScheduledExecutorService timers,
      TempRelayAuthorization authorization) {
    this.authorization = authorization;
    this.fileGrants = fileGrants;
    this.local = local;
    this.remote = remote;
    this.nodes = nodes;
    this.keys = keys;
    this.timers = timers;
  }

  @Override
  public Publication publish(
      TempExecutionTarget execution,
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
    String sourceKey = RelayTypes.encodePublicKey(keys.publicKey());
    BrowserSource holder = new BrowserSource(execution.actor(), operationId);
    boolean grantIssued = false;
    String resetCode = "none";
    try {
      FileGrants.Result grant =
          fileGrants.issueSource(
              execution.actor(),
              operationId,
              execution.space(),
              sourceKey,
              new FileGrants.Request(
                  execution.environment(),
                  operationId,
                  execution.cwd(),
                  execution.session(),
                  execution.rootThread(),
                  null,
                  null));
      grantIssued = true;
      var route =
          nodes
              .route(new EnvironmentId(execution.environment()))
              .orElseThrow(TempRelayErrors::offline);
      var admission =
          new RelayTarget.RelayAdmission(
              execution.environment(),
              UUID.fromString(grant.daemonInstanceId()),
              null,
              execution.environment(),
              sourceKey);
      MuxTransport carrier;
      log.info(
          "Opening Temp relay operationId={} environmentId={} daemonInstanceId={} route={}",
          operationId,
          execution.environment(),
          grant.daemonInstanceId(),
          route.local() ? "local" : "remote");
      if (route.local()) {
        RelayTarget.AdmissionResult opened = local.openAcknowledged(admission);
        if (opened.failure() != null) {
          throw TempRelayErrors.admissionFailure(opened.failure());
        }
        carrier = opened;
      } else {
        carrier = remote.openAdmission(route, admission);
      }
      if (carrier == null) {
        throw TempRelayErrors.offline();
      }
      log.info("Opened Temp relay operationId={}", operationId);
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
            FileOpen fileOpen =
                FileOpen.newBuilder()
                    .setMode("upload")
                    .setName(filename)
                    .setMediaType(mediaType)
                    .setSize(size)
                    .setSha256(sha256)
                    .build();
            EndToEndOpen endToEndOpen =
                EndToEndOpen.newBuilder()
                    .setReference(operationId.toString())
                    .setParams(ByteString.copyFrom(fileOpen.toByteArray()))
                    .build();
            try (var file = session.open("file", 2, endToEndOpen.toByteArray())) {
              FileReply admissionReply = FileReply.parseFrom(file.awaitAcknowledgment());
              String status = admissionReply.getStatus();
              if (!"SEND".equals(status) && !"RESULT".equals(status)) {
                throw DomainException.conflict(
                    "TEMP_PUBLISH_REJECTED", "The host rejected the Temp publication");
              }
              if ("SEND".equals(status)) {
                writeContent(content, file.output(), size, sha256);
              }
              file.output().close();
              byte[] receipt = MuxMessages.read(file.input(), MAX_RECEIPT_BYTES);
              if (receipt == null) {
                throw new IOException("Missing Temp publication response");
              }
              FileReply result = FileReply.parseFrom(receipt);
              if (!"COMPLETE".equals(result.getStatus())) {
                throw DomainException.conflict(
                    "TEMP_PUBLISH_UNAVAILABLE", "Studio could not register the Temp publication");
              }
              long receiptId = result.getReceiptId();
              if (receiptId <= 0) {
                throw new IOException("Host returned an invalid Temp receipt");
              }
              var reference =
                  authorization.authorizeRead(execution.actor(), execution.space(), receiptId);
              String cwd = execution.cwd();
              if (!reference.environmentId().equals(execution.environment())
                  || !reference.cwd().equals(cwd)
                  || !reference.filename().equals(filename)
                  || reference.sizeBytes() != size
                  || !reference.sha256().equals(sha256)
                  || !reference.mediaType().equals(mediaType)) {
                throw new IOException("Host returned a receipt for a different Temp publication");
              }
              String separator =
                  cwd.endsWith("/") || (!cwd.startsWith("/") && cwd.endsWith("\\")) ? "" : "/";
              return new Publication(
                  reference.managedEntryId(), filename, cwd + separator + reference.relativePath());
            }
          }
        } finally {
          deadline.cancel(false);
        }
      } catch (IOException failure) {
        resetCode = originalResetCode(failure);
        throw failure;
      } finally {
        log.info("Closing Temp relay operationId={} resetCode={}", operationId, resetCode);
      }
    } catch (IOException | UncheckedIOException unavailable) {
      log.warn(
          "Temp relay failed operationId={} resetCode={}",
          operationId,
          originalResetCode(unavailable));
      throw DomainException.unavailable(
          "TEMP_PUBLISH_UNAVAILABLE", "Unable to publish the host Temp attachment", unavailable);
    } finally {
      if (grantIssued) {
        try {
          fileGrants.holderDisconnected(holder, null);
        } catch (RuntimeException failure) {
          log.warn(
              "Could not stop renewing Temp upload grant: {}", failure.getClass().getSimpleName());
        }
      }
    }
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

  private static String originalResetCode(Throwable failure) {
    for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
      if (cause instanceof MuxException muxFailure) {
        return Integer.toUnsignedString(muxFailure.code());
      }
    }
    return "none";
  }
}
