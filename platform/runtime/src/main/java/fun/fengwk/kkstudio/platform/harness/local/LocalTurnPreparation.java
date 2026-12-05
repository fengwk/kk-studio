package fun.fengwk.kkstudio.platform.harness.local;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.databind.node.ObjectNode;

import fun.fengwk.kkstudio.harness.api.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.TurnIdentity.AgentSnapshot;
import fun.fengwk.kkstudio.harness.api.TurnIdentity.Placement;
import fun.fengwk.kkstudio.harness.api.history.EntryPath;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityCall;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityCatalog;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityExecutionListener;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityExecutionRequest;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityIds;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityResult;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityTransport;
import fun.fengwk.kkstudio.harness.local.LocalAgentDriver;
import fun.fengwk.kkstudio.harness.local.LocalHistoryHandoff;
import fun.fengwk.kkstudio.harness.local.LocalTurnStore;
import fun.fengwk.kkstudio.harness.model.HarnessJson;
import fun.fengwk.kkstudio.platform.daemon.localturn.EnvironmentLocalTurnClients;
import fun.fengwk.kkstudio.platform.daemon.protocol.LocalRuntimeProbe;
import fun.fengwk.kkstudio.platform.daemon.protocol.LocalTurnControl;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;

import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * Probes the READY host and, when the native history cannot be reused, writes the visible handoff
 * before Harness freezes the turn. Host I/O stays outside the admission transaction.
 */
@Component
public final class LocalTurnPreparation {
  private final HarnessStore store;
  private final ObjectProvider<EnvironmentLocalTurnClients> clients;
  private final EnvironmentCapabilityTransport transport;

  public LocalTurnPreparation(HarnessStore store, ObjectProvider<EnvironmentLocalTurnClients> clients,
      EnvironmentCapabilityTransport transport) {
    this.store = store;
    this.clients = clients;
    this.transport = transport;
  }

  public AgentSnapshot prepare(AgentSnapshot agent, Placement placement, UUID threadId, UUID actorId) {
    if (agent == null || placement == null || !LocalAgentDriver.ID.equals(agent.driverId())) {
      return agent;
    }
    if (TransactionSynchronizationManager.isActualTransactionActive()) {
      throw new IllegalStateException("Local turn preparation must run outside a transaction");
    }
    ObjectNode parameters = (ObjectNode) HarnessJson.STRICT_DECIMAL.readTree(agent.effectiveParameters());
    String runtime = parameters.path("agent").path("runtime").asString("");
    String version = probe(placement.environmentId(), runtime);
    boolean available = !version.isBlank();
    if (available) {
      parameters.put("localRuntimeVersion", version);
      parameters.put("localHistoryAvailable", true);
    }
    if (!available || !canReuse(threadId, actorId, agent, placement, version)) {
      String handoff = handoff(threadId, placement);
      if (!handoff.isBlank()) {
        parameters.put("localHandoff", handoff);
      }
    }
    return new AgentSnapshot(agent.agentId(), agent.ownerId(), agent.version(), agent.driverId(),
        agent.settings(), parameters.toString());
  }

  private boolean canReuse(UUID threadId, UUID actorId, AgentSnapshot agent, Placement placement, String version) {
    ObjectNode parameters = (ObjectNode) HarnessJson.STRICT_DECIMAL.readTree(agent.effectiveParameters());
    parameters.put("localRuntimeVersion", version);
    AgentSnapshot probed = new AgentSnapshot(agent.agentId(), agent.ownerId(), agent.version(),
        agent.driverId(), agent.settings(), parameters.toString());
    return Boolean.TRUE.equals(store.readSnapshot(tx -> {
      var thread = tx.threads().find(threadId).orElse(null);
      if (thread == null) {
        return false;
      }
      var binding = tx.driverStorage(LocalAgentDriver.ID, LocalTurnStore.class).binding(threadId).orElse(null);
      if (binding == null) {
        return false;
      }
      var identity = new TurnIdentity(UUID.randomUUID(), actorId, probed, placement, "probe", thread.headEntryId());
      return LocalAgentDriver.matches(binding, LocalAgentDriver.binding(thread, identity, thread.headEntryId(), null));
    }));
  }

  private String probe(UUID environmentId, String runtime) {
    if (runtime.isBlank()) {
      return "";
    }
    var client = clients.orderedStream().findFirst().flatMap(found -> found.localTurn(environmentId));
    if (client.isEmpty()) {
      return "";
    }
    try {
      var result = client.get().exchange(LocalTurnControl.newBuilder()
          .setTurnId(UUID.randomUUID().toString()).setRequestId(UUID.randomUUID().toString())
          .setProbe(LocalRuntimeProbe.newBuilder().addRuntimes(runtime)).build(), Duration.ofSeconds(15))
          .get(16, TimeUnit.SECONDS);
      var capability = result.getCapabilitiesList().stream()
          .filter(item -> runtime.equals(item.getRuntime())).findFirst();
      return capability.filter(item -> item.getInstalled() && item.getSupported())
          .map(item -> item.getVersion()).orElse("");
    } catch (Exception unavailable) {
      return "";
    }
  }

  private String handoff(UUID threadId, Placement placement) {
    EntryPath path = store.readSnapshot(tx -> tx.threads().find(threadId)
        .map(thread -> tx.entries().loadPath(thread.headEntryId())).orElse(null));
    if (path == null) {
      return "";
    }
    var rendered = LocalHistoryHandoff.create(path, path.head().id(), placement.cwd(),
        placement.environmentId(), path.head().id());
    var descriptor = EnvironmentCapabilityCatalog.require(EnvironmentCapabilityIds.FS_WRITE);
    var arguments = HarnessJson.STRICT_DECIMAL.createObjectNode().put("path", rendered.path())
        .put("content", rendered.markdown()).toString();
    var terminal = new CompletableFuture<EnvironmentCapabilityResult>();
    try {
      transport.invoke(EnvironmentId.of(placement.environmentId()),
          new EnvironmentCapabilityExecutionRequest(descriptor,
              new EnvironmentCapabilityCall(UUID.randomUUID().toString(), arguments),
              descriptor.defaultTimeout()),
          new EnvironmentCapabilityExecutionListener() {
            @Override public void onPartial(EnvironmentCapabilityResult ignored) {}
            @Override public void onComplete(EnvironmentCapabilityResult result) { terminal.complete(result); }
            @Override public void onError(Throwable error) { terminal.completeExceptionally(error); }
            @Override public void onExitConfirmed() {}
          });
      var result = terminal.get(descriptor.defaultTimeout().toMillis(), TimeUnit.MILLISECONDS);
      return result.error() ? "" : rendered.context();
    } catch (Exception unavailable) {
      return "";
    }
  }
}
