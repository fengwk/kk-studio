package fun.fengwk.kkstudio.platform.daemon.transport;

import fun.fengwk.kkstudio.mux.MuxSession;
import fun.fengwk.kkstudio.platform.daemon.ide.EnvironmentIdeStream;
import fun.fengwk.kkstudio.platform.daemon.localturn.AgentTurnSubscription;
import fun.fengwk.kkstudio.platform.daemon.localturn.EnvironmentAgentTurnStreams;
import fun.fengwk.kkstudio.platform.daemon.protocol.AgentTurnOpen;
import fun.fengwk.kkstudio.platform.daemon.protocol.IdeStreamOpen;
import fun.fengwk.kkstudio.platform.daemon.server.DaemonConnectionIdentity;

import java.io.IOException;
import java.util.Objects;

/** Opens Studio-originated IDE streams on a registered daemon Mux connection. */
public final class DaemonMuxIdeStreams
    implements EnvironmentIdeStream, EnvironmentAgentTurnStreams {
  private final DaemonConnectionIdentity identity;
  private final MuxSession session;

  public DaemonMuxIdeStreams(DaemonConnectionIdentity identity, MuxSession session) {
    this.identity = Objects.requireNonNull(identity, "identity");
    this.session = Objects.requireNonNull(session, "session");
  }

  @Override
  public DaemonConnectionIdentity identity() {
    return identity;
  }

  @Override
  public Exchange open(IdeStreamOpen request) throws IOException {
    return MuxIdeStream.open(session, request);
  }

  @Override
  public AgentTurnSubscription openAgentTurn(AgentTurnOpen open) throws IOException {
    return MuxAgentTurnStream.open(session, open);
  }
}
