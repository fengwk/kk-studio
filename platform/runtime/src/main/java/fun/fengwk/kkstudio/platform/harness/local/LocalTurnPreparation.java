package fun.fengwk.kkstudio.platform.harness.local;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.databind.node.ObjectNode;

import fun.fengwk.kkstudio.harness.api.TurnIdentity.AgentSnapshot;
import fun.fengwk.kkstudio.harness.api.TurnIdentity.Placement;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityUnavailableException;
import fun.fengwk.kkstudio.harness.local.LocalAgentDriver;
import fun.fengwk.kkstudio.harness.model.HarnessJson;
import fun.fengwk.kkstudio.platform.daemon.localturn.EnvironmentLocalTurnClients;
import fun.fengwk.kkstudio.platform.daemon.protocol.LocalRuntimeCapability;
import fun.fengwk.kkstudio.platform.daemon.protocol.LocalRuntimeProbe;
import fun.fengwk.kkstudio.platform.daemon.protocol.LocalTurnControl;

import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** Captures runtime version evidence from the local READY route before turn admission. */
@Component
public final class LocalTurnPreparation {
  private static final Duration TIMEOUT = Duration.ofSeconds(5);
  private final ObjectProvider<EnvironmentLocalTurnClients> clients;

  public LocalTurnPreparation(ObjectProvider<EnvironmentLocalTurnClients> clients) {
    this.clients = clients;
  }

  public AgentSnapshot prepare(AgentSnapshot agent, Placement placement) {
    if (placement == null || !LocalAgentDriver.ID.equals(agent.driverId())) {
      return agent;
    }
    if (TransactionSynchronizationManager.isActualTransactionActive()) {
      throw new IllegalStateException("Local turn preparation must run outside a transaction");
    }
    ObjectNode parameters =
        (ObjectNode) HarnessJson.STRICT_DECIMAL.readTree(agent.effectiveParameters());
    String runtime = parameters.path("agent").path("runtime").asString("");
    var evidence = probe(placement.environmentId(), runtime);
    if (evidence == null) {
      return agent;
    }
    // PROBE describes the runtime, not the existence or validity of any native session history.
    parameters.put("localRuntimeVersion", evidence.getVersion());
    parameters
        .putObject("localRuntimeCapabilities")
        .put("answer", evidence.getAnswer())
        .put("compact", evidence.getCompact())
        .put("nativeAgent", evidence.getNativeAgent())
        .put("steer", evidence.getSteer());
    return new AgentSnapshot(
        agent.agentId(),
        agent.ownerId(),
        agent.version(),
        agent.driverId(),
        agent.settings(),
        parameters.toString());
  }

  private LocalRuntimeCapability probe(UUID environmentId, String runtime) {
    if (runtime.isBlank()) {
      return null;
    }
    var client =
        clients.stream().flatMap(source -> source.localTurn(environmentId).stream()).findFirst();
    if (client.isEmpty()) {
      return null;
    }
    var request =
        LocalTurnControl.newBuilder()
            .setTurnId(UUID.randomUUID().toString())
            .setRequestId(UUID.randomUUID().toString())
            .setProbe(LocalRuntimeProbe.newBuilder().addRuntimes(runtime))
            .build();
    try {
      var result =
          client.get().exchange(request, TIMEOUT).get(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
      if (!result.getErrorCode().isEmpty()
          || !request.getTurnId().equals(result.getTurnId())
          || !request.getRequestId().equals(result.getRequestId())) {
        return null;
      }
      return result.getCapabilitiesList().stream()
          .filter(
              item ->
                  runtime.equals(item.getRuntime())
                      && item.getInstalled()
                      && item.getSupported()
                      && !item.getVersion().isBlank())
          .findFirst()
          .orElse(null);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("Local runtime probe interrupted", interrupted);
    } catch (ExecutionException
        | TimeoutException
        | EnvironmentCapabilityUnavailableException unavailable) {
      // A missing probe is not evidence of an installed runtime or recoverable history.
      return null;
    }
  }
}
