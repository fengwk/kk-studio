package fun.fengwk.kkstudio.platform.daemon.transport;

import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityRegistry;
import fun.fengwk.kkstudio.mux.MuxSession;
import fun.fengwk.kkstudio.platform.daemon.DaemonConnectionIdentity;
import fun.fengwk.kkstudio.platform.daemon.ide.EnvironmentIdeStream;
import fun.fengwk.kkstudio.platform.daemon.localturn.AgentTurnSubscription;
import fun.fengwk.kkstudio.platform.daemon.localturn.EnvironmentAgentTurnStreams;
import fun.fengwk.kkstudio.platform.daemon.protocol.AgentTurnOpen;
import fun.fengwk.kkstudio.platform.daemon.protocol.IdeStreamOpen;
import fun.fengwk.kkstudio.platform.daemon.server.DaemonSession;

import java.io.IOException;
import java.util.Objects;
import java.util.concurrent.ScheduledExecutorService;
import java.util.function.Predicate;

/** Opens Studio-originated IDE streams on a registered daemon Mux connection. */
public final class DaemonMuxIdeStreams
    implements EnvironmentIdeStream, EnvironmentAgentTurnStreams {
  private final DaemonConnectionIdentity identity;
  private final MuxSession session;
  private final ScheduledExecutorService timers;
  private volatile Predicate<String> enabled;

  DaemonMuxIdeStreams(
      DaemonConnectionIdentity identity, MuxSession session, ScheduledExecutorService timers) {
    this(identity, session, timers, ignored -> false);
  }

  DaemonMuxIdeStreams(
      DaemonConnectionIdentity identity,
      MuxSession session,
      ScheduledExecutorService timers,
      Predicate<String> enabled) {
    this.identity = Objects.requireNonNull(identity, "identity");
    this.session = Objects.requireNonNull(session, "session");
    this.timers = Objects.requireNonNull(timers, "timers");
    this.enabled = enabled;
  }

  void bind(DaemonSession daemon) {
    enabled = daemon::supports;
  }

  @Override
  public DaemonConnectionIdentity identity() {
    return identity;
  }

  @Override
  public Exchange open(IdeStreamOpen request) throws IOException {
    requireEnabled(EnvironmentCapabilityRegistry.supportsIdeStream(enabled));
    return MuxIdeStream.open(session, request);
  }

  @Override
  public AgentTurnSubscription openAgentTurn(AgentTurnOpen open) throws IOException {
    requireEnabled(EnvironmentCapabilityRegistry.supportsAgentTurnStream(enabled));
    return MuxAgentTurnStream.open(session, open, timers);
  }

  private static void requireEnabled(boolean capabilityEnabled) throws IOException {
    if (!capabilityEnabled) {
      throw new IOException("Capability unavailable");
    }
  }
}
