package fun.fengwk.kkstudio.platform.daemon.localturn;

import fun.fengwk.kkstudio.platform.daemon.protocol.AgentTurnOpen;
import fun.fengwk.kkstudio.platform.daemon.protocol.LocalTurnControl;
import fun.fengwk.kkstudio.platform.daemon.protocol.LocalTurnResult;

import java.io.IOException;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;

/** Harness-independent API for local controls and committed-cursor AgentTurn subscriptions. */
public interface EnvironmentLocalTurnClient {
  LocalTurnRouteIdentity routeIdentity();

  CompletableFuture<LocalTurnResult> exchange(LocalTurnControl control, Duration timeout);

  AgentTurnSubscription subscribe(AgentTurnOpen open) throws IOException;
}
