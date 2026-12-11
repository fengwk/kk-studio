package fun.fengwk.kkstudio.web.daemon;

import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.mux.MuxStream;
import fun.fengwk.kkstudio.mux.MuxTransport;
import fun.fengwk.kkstudio.platform.cluster.RelayGrants;
import fun.fengwk.kkstudio.platform.cluster.TempRelayAuthorization;
import fun.fengwk.kkstudio.platform.cluster.TempRelayAuthorization.Publication;
import fun.fengwk.kkstudio.platform.cluster.TempRelayAuthorization.UploadGrant;
import fun.fengwk.kkstudio.platform.daemon.protocol.RelayRtcSignal;
import fun.fengwk.kkstudio.platform.daemon.protocol.TempPublication;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayConnections;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayTickets.CopyScope;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayTickets.Daemon;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayTickets.ExecScope;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayTickets.FileIntent;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayTickets.Operation;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

/** Target-owner admission shared by local relay OPEN and authenticated cluster ingress. */
@Component
@Slf4j
final class RelayTarget {
  private static final ObjectMapper JSON = JsonMapper.builder().build();
  private final RelayConnections connections;
  private final RelayGrants grants;
  private final TempRelayAuthorization temp;
  private final Clock clock;
  private final ConcurrentHashMap<String, UploadGrant> uploads = new ConcurrentHashMap<>();
  private final ConcurrentHashMap<String, PendingRtc> rtc = new ConcurrentHashMap<>();

  private record PendingRtc(Open admission, Consumer<String> reply) {}

  RelayTarget(
      RelayConnections connections, RelayGrants grants, TempRelayAuthorization temp, Clock clock) {
    this.connections = connections;
    this.grants = grants;
    this.temp = temp;
    this.clock = clock;
  }

  // Operation setup from source admission, distinct from the source's relay OPEN.
  record Open(
      String ticketRef,
      String sourceKey,
      Daemon target,
      Operation operation,
      long expiresAt,
      UUID actor,
      UUID space,
      FileIntent file,
      ExecScope execGrant,
      CopyScope copyScope) {}

  private record FileGrant(
      String cwd, UUID operationId, String operationKey, UUID managedEntryId) {}

  private record CopyGrant(
      UUID executionId, UUID turnId, UUID operationId, String mode, String path) {}

  private record DaemonOpen(
      String ticketRef,
      String sourceKey,
      Daemon target,
      Operation operation,
      long expiresAt,
      FileGrant file,
      ExecScope execGrant,
      CopyGrant copyGrant,
      List<String> stunUrls) {}

  Opened open(Daemon target, byte[] params) throws IOException {
    return open(target, params, null);
  }

  Opened open(Daemon target, byte[] params, List<String> stunUrls) throws IOException {
    return open(target, JSON.readValue(params, Open.class), params, stunUrls);
  }

  Opened open(Open setup, List<String> stunUrls) throws IOException {
    return open(setup.target(), setup, JSON.writeValueAsBytes(setup), stunUrls);
  }

  private Opened open(Daemon target, Open open, byte[] params, List<String> stunUrls)
      throws IOException {
    if (open == null
        || open.ticketRef() == null
        || open.sourceKey() == null
        || !target.equals(open.target())
        || !grants.isCurrent(target)) {
      return null;
    }
    if (open.expiresAt() <= clock.millis()) {
      throw new IOException("Relay grant is no longer valid");
    }
    if (open.operation() == Operation.EXEC) {
      if (open.file() != null || open.execGrant() == null || open.copyScope() != null) {
        throw new IOException("Exec grant metadata is incomplete");
      }
      byte[] daemonParams =
          JSON.writeValueAsBytes(
              new DaemonOpen(
                  open.ticketRef(),
                  open.sourceKey(),
                  target,
                  open.operation(),
                  open.expiresAt(),
                  null,
                  open.execGrant(),
                  null,
                  stunUrls));
      MuxStream stream = connections.open(target, daemonParams);
      return stream == null ? null : new Opened(stream, () -> {}, stunUrls == null ? null : open);
    }
    if (open.operation() != Operation.FILE || open.execGrant() != null) {
      throw new IOException("Invalid relay operation scope");
    }
    if (open.copyScope() != null) {
      CopyScope copy = open.copyScope();
      if (open.file() != null || !grants.allowCopy(copy, open.actor(), open.space(), target)) {
        throw new IOException("Copy grant denied by the target owner");
      }
      byte[] daemonParams =
          JSON.writeValueAsBytes(
              new DaemonOpen(
                  open.ticketRef(),
                  open.sourceKey(),
                  target,
                  open.operation(),
                  open.expiresAt(),
                  null,
                  null,
                  new CopyGrant(
                      copy.executionId(),
                      copy.turnId(),
                      copy.operationId(),
                      copy.mode(),
                      copy.path()),
                  stunUrls));
      MuxStream stream = connections.open(target, daemonParams);
      return stream == null ? null : new Opened(stream, () -> {}, stunUrls == null ? null : open);
    }
    if (open.file() == null) {
      byte[] metadata = params;
      if (stunUrls != null) {
        var rtcMetadata = (ObjectNode) JSON.readTree(params);
        rtcMetadata.set("stunUrls", JSON.valueToTree(stunUrls));
        metadata = JSON.writeValueAsBytes(rtcMetadata);
      }
      MuxStream stream = connections.open(target, metadata);
      return stream == null ? null : new Opened(stream, () -> {}, stunUrls == null ? null : open);
    }
    FileIntent file = open.file();
    UploadGrant upload = null;
    FileGrant resolved;
    try {
      if (file.receiptId() != null) {
        var receipt = temp.authorizeRead(open.actor(), open.space(), file.receiptId());
        if (!target.environmentId().equals(receipt.environmentId())) {
          throw new IOException("Temp receipt target mismatch");
        }
        resolved = new FileGrant(null, null, null, receipt.managedEntryId());
      } else {
        upload =
            temp.authorizeUpload(
                open.actor(),
                open.space(),
                target,
                file.cwd(),
                file.sessionId(),
                file.createRequestHash(),
                file.operationId());
        resolved = new FileGrant(upload.cwd(), upload.operationId(), upload.operationKey(), null);
      }
    } catch (DomainException | IllegalArgumentException denied) {
      throw new IOException("File grant denied by the target owner", denied);
    }
    byte[] daemonParams =
        JSON.writeValueAsBytes(
            new DaemonOpen(
                open.ticketRef(),
                open.sourceKey(),
                target,
                open.operation(),
                open.expiresAt(),
                resolved,
                null,
                null,
                stunUrls));
    Runnable release = () -> {};
    if (upload != null) {
      if (uploads.putIfAbsent(open.ticketRef(), upload) != null) {
        throw new IOException("Temp grant is already active");
      }
      UploadGrant admitted = upload;
      release = () -> uploads.remove(open.ticketRef(), admitted);
    }
    boolean attached = false;
    try {
      MuxStream stream = connections.open(target, daemonParams);
      attached = stream != null;
      return attached ? new Opened(stream, release, stunUrls == null ? null : open) : null;
    } finally {
      if (!attached) {
        release.run();
      }
    }
  }

  void offerRtc(Open admission, String sdp, Consumer<String> reply) {
    if (admission.expiresAt() <= clock.millis() || !grants.isCurrent(admission.target())) {
      return;
    }
    var pending = new PendingRtc(admission, reply);
    if (rtc.putIfAbsent(admission.ticketRef(), pending) == null
        && !connections.signal(
            admission.target(),
            RelayRtcSignal.newBuilder()
                .setTicketRef(admission.ticketRef())
                .setOffer(sdp)
                .build())) {
      rtc.remove(admission.ticketRef(), pending);
    }
  }

  void answerRtc(Daemon authenticated, RelayRtcSignal signal) {
    var pending = rtc.get(signal.getTicketRef());
    if (pending != null
        && pending.admission().target().equals(authenticated)
        && pending.admission().expiresAt() > clock.millis()
        && grants.isCurrent(authenticated)
        && rtc.remove(signal.getTicketRef(), pending)) {
      pending.reply().accept(signal.getAnswer());
    }
  }

  void cancelRtc(Open admission) {
    if (admission != null) {
      rtc.computeIfPresent(
          admission.ticketRef(),
          (ref, pending) -> pending.admission() == admission ? null : pending);
    }
  }

  UUID register(Daemon authenticated, TempPublication report) {
    UploadGrant grant = uploads.get(report.getTicketRef());
    if (grant == null) {
      return null;
    }
    try {
      if (!grants.isCurrent(authenticated)) {
        return null;
      }
      return temp.register(
          grant,
          authenticated,
          new Publication(
              UUID.fromString(report.getOperationId()),
              UUID.fromString(report.getManagedEntryId()),
              report.getFilename(),
              report.getMediaType(),
              report.getSizeBytes(),
              report.getSha256(),
              report.getRelativePath(),
              Instant.ofEpochMilli(report.getExpiresAtMs())));
    } catch (DomainException | IllegalArgumentException denied) {
      return null;
    } catch (RuntimeException failure) {
      log.warn("Temp receipt registration failed: {}", failure.getClass().getSimpleName());
      return null;
    }
  }

  record Opened(MuxStream stream, Runnable release, Open rtcAdmission) implements MuxTransport {
    @Override
    public InputStream input() {
      return stream.input();
    }

    @Override
    public OutputStream output() {
      return stream.output();
    }

    @Override
    public void close() throws IOException {
      try {
        release.run();
      } finally {
        stream.close();
      }
    }
  }
}
