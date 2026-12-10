package fun.fengwk.kkstudio.platform.daemon.transport;

import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityCatalog;
import fun.fengwk.kkstudio.mux.MuxException;
import fun.fengwk.kkstudio.mux.MuxMessages;
import fun.fengwk.kkstudio.mux.MuxSession;
import fun.fengwk.kkstudio.mux.MuxStream;
import fun.fengwk.kkstudio.platform.daemon.protocol.CapabilityHandshake;
import fun.fengwk.kkstudio.platform.daemon.protocol.CapabilitySelection;
import fun.fengwk.kkstudio.platform.daemon.protocol.ControlFraming;
import fun.fengwk.kkstudio.platform.daemon.protocol.ControlProtocolCodec;
import fun.fengwk.kkstudio.platform.daemon.protocol.ControlProtocolException;
import fun.fengwk.kkstudio.platform.daemon.protocol.Envelope;
import fun.fengwk.kkstudio.platform.daemon.server.DaemonSession;

import java.io.EOFException;
import java.io.IOException;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/** One attempt on the already authenticated management Mux, with an independent writer. */
final class DaemonMuxCapabilities {
  private static final Pattern NAME = Pattern.compile("[a-z][a-z0-9]*(?:[._-][a-z0-9]+)*");
  private static final Set<String> TOOLS =
      EnvironmentCapabilityCatalog.descriptors().stream()
          .map(descriptor -> descriptor.id().value())
          .collect(Collectors.toUnmodifiableSet());
  private static final Set<String> FEATURES = Set.of("file", "exec", "local-agent", "lsp");
  private static final String IDE_BUILD = ManagedRuntimeManifest.codeServerBuild();

  private DaemonMuxCapabilities() {}

  static MuxStream start(
      MuxSession mux,
      ScheduledExecutorService timers,
      DaemonSession session,
      BiConsumer<Envelope, DaemonMuxControlChannel> receive) {
    try {
      MuxStream stream = mux.open("capabilities", 0, new byte[0]);
      Thread.startVirtualThread(() -> run(mux, stream, timers, session, receive));
      return stream;
    } catch (IOException failure) {
      logFailure(failure);
      return null;
    }
  }

  private static void run(
      MuxSession mux,
      MuxStream stream,
      ScheduledExecutorService timers,
      DaemonSession session,
      BiConsumer<Envelope, DaemonMuxControlChannel> receive) {
    try (stream) {
      var deadline =
          timers.schedule(
              () -> reset(stream), DaemonMuxSession.CONTROL_TIMEOUT_SECONDS, TimeUnit.SECONDS);
      CapabilitySelection selection;
      try {
        selection = handshake(stream);
      } finally {
        deadline.cancel(false);
      }
      var channel = new DaemonMuxControlChannel(mux, stream, timers, false, () -> reset(stream));
      try {
        if (!session.applyCapabilities(channel, Set.copyOf(selection.getEnabledList()))) {
          return;
        }
        for (; ; ) {
          byte[] body = MuxMessages.read(stream.input(), ControlFraming.MAX_MESSAGE_BYTES);
          if (body == null) {
            return;
          }
          Envelope envelope = ControlProtocolCodec.decodeBinary(body);
          if (selection.getEnabledCount() == 0) {
            throw new ControlProtocolException("Business envelope without an enabled capability");
          }
          if (ControlProtocolCodec.isManagement(envelope.getMessageType())) {
            throw new ControlProtocolException("Management envelope on capabilities stream");
          }
          receive.accept(envelope, channel);
        }
      } finally {
        session.capabilitiesClosed(channel);
        channel.close();
      }
    } catch (IOException | ControlProtocolException failure) {
      logFailure(failure);
    }
  }

  private static void logFailure(Exception failure) {
    // Rejection, malformed messages and timeout end this attempt, not management.
    System.getLogger(DaemonMuxCapabilities.class.getName())
        .log(
            System.Logger.Level.DEBUG,
            "Daemon capabilities stream ended: {0}",
            failure.getClass().getSimpleName());
  }

  private static CapabilitySelection handshake(MuxStream stream) throws IOException {
    if (stream.awaitAcknowledgment().length != 0) {
      throw new ControlProtocolException("Expected empty capabilities ACK");
    }
    var catalog = readHandshake(stream);
    if (!catalog.hasCatalog() || !catalog.getCatalog().getUnknownFields().asMap().isEmpty()) {
      throw new ControlProtocolException("Expected capability catalog");
    }
    var seen = new HashSet<String>();
    var selection = CapabilitySelection.newBuilder();
    for (var entry : catalog.getCatalog().getEntriesList()) {
      String name = entry.getName();
      if (!NAME.matcher(name).matches()
          || !seen.add(name)
          || entry.getVersion() == 0
          || !entry.getUnknownFields().asMap().isEmpty()
          || (entry.hasRuntimeBuild() && entry.getRuntimeBuild().isBlank())
          || (name.equals("ide") && !entry.hasRuntimeBuild())) {
        throw new ControlProtocolException("Invalid capability descriptor");
      }
      if (matches(
          entry.getVersion(),
          name,
          entry.hasRuntimeBuild() ? entry.getRuntimeBuild() : null,
          IDE_BUILD)) {
        selection.addEnabled(name);
      }
    }
    CapabilitySelection enabled = selection.build();
    MuxMessages.write(
        stream.output(),
        CapabilityHandshake.newBuilder().setSelection(enabled).build().toByteArray(),
        ControlFraming.MAX_MESSAGE_BYTES);
    var applied = readHandshake(stream);
    if (!applied.hasApplied() || !applied.getApplied().getUnknownFields().asMap().isEmpty()) {
      throw new ControlProtocolException("Expected capability selection applied");
    }
    return enabled;
  }

  static boolean matches(int version, String name, String advertisedBuild, String trustedBuild) {
    return version == 1
        && ("ide".equals(name)
            ? trustedBuild != null && trustedBuild.equals(advertisedBuild)
            : advertisedBuild == null && (TOOLS.contains(name) || FEATURES.contains(name)));
  }

  private static CapabilityHandshake readHandshake(MuxStream stream) throws IOException {
    byte[] body = MuxMessages.read(stream.input(), ControlFraming.MAX_MESSAGE_BYTES);
    if (body == null) {
      throw new EOFException("Missing capability handshake");
    }
    var message = CapabilityHandshake.parseFrom(body);
    if (!message.getUnknownFields().asMap().isEmpty()) {
      throw new ControlProtocolException("Unknown capability handshake fields");
    }
    return message;
  }

  static void reset(MuxStream stream) {
    try {
      stream.reset(MuxException.CANCEL, "capabilities ended");
    } catch (IOException closed) {
      // The carrier or stream already ended.
    }
  }
}
