package fun.fengwk.kkstudio.platform.daemon.localturn;

import fun.fengwk.kkstudio.platform.daemon.protocol.AgentTurnOpen;

import java.io.IOException;

/** Opens AgentTurn streams on one already registered daemon connection. */
public interface EnvironmentAgentTurnStreams {
  AgentTurnSubscription openAgentTurn(AgentTurnOpen open) throws IOException;
}
