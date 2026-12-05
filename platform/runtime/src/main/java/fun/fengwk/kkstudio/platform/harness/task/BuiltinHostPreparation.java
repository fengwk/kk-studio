package fun.fengwk.kkstudio.platform.harness.task;

import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.api.TurnIdentity.AgentSnapshot;
import fun.fengwk.kkstudio.harness.api.TurnIdentity.Placement;
import fun.fengwk.kkstudio.harness.builtin.driver.BuiltinExecution;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityBusyException;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityCall;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityCatalog;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityExecutionHandle;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityExecutionListener;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityExecutionRequest;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityIds;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityResult;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilitySendUncertainException;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityTerminationCause;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityTransport;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityUnavailableException;
import fun.fengwk.kkstudio.harness.model.HarnessJson;
import fun.fengwk.kkstudio.platform.environment.EnvironmentRepository;
import fun.fengwk.kkstudio.platform.environment.registry.EnvironmentConnection;
import fun.fengwk.kkstudio.platform.environment.registry.EnvironmentRegistry;
import fun.fengwk.kkstudio.platform.plugin.PluginRegistry;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** Reads the host exactly once before admission. Only the verified snapshot is persisted. */
@Component
@Slf4j
public class BuiltinHostPreparation {
  private static final String FIELD = "builtinPromptHost";
  private static final String UNAVAILABLE = "AGENT_CONTEXT_UNAVAILABLE";
  private static final String FAILED = "Could not read Agent context from the selected Environment";

  private final EnvironmentCapabilityTransport transport;
  private final EnvironmentRepository environments;
  private final EnvironmentRegistry connections;
  private final PluginRegistry plugins;

  public BuiltinHostPreparation(
      EnvironmentCapabilityTransport transport,
      EnvironmentRepository environments,
      EnvironmentRegistry connections,
      PluginRegistry plugins) {
    this.transport = transport;
    this.environments = environments;
    this.connections = connections;
    this.plugins = plugins;
  }

  public AgentSnapshot prepare(AgentSnapshot agent, Placement placement) {
    if (TransactionSynchronizationManager.isActualTransactionActive()) {
      throw new IllegalStateException("Agent context preparation must run outside a transaction");
    }
    if (!BuiltinExecution.DRIVER.equals(agent.driverId())) {
      return agent;
    }
    var parameters = (ObjectNode) HarnessJson.STRICT.readTree(agent.effectiveParameters());
    var config = parameters.path("agent");
    List<String> pluginNames =
        config.path("tools").valueStream().anyMatch(tool -> "shell".equals(tool.asText()))
            ? plugins.plugins().stream().map(plugin -> plugin.descriptor().pluginId()).toList()
            : List.of();
    Frozen frozen;
    if (placement == null) {
      frozen =
          new Frozen(CurrentEnvironmentContext.none(), null, pluginNames, HostAgentContext.EMPTY);
    } else {
      EnvironmentId id = EnvironmentId.of(placement.environmentId());
      var environment = environments.getById(placement.environmentId());
      if (environment == null || environment.getArchivedAt() != null) {
        throw DomainException.conflict("TURN_PLACEMENT_CHANGED", "Session Environment changed");
      }
      var ready = connections.find(id).map(EnvironmentConnection::readyMetadata).orElse(null);
      var host = ready == null ? null : ready.hostInfo();
      var arguments = HarnessJson.STRICT.createObjectNode().put("cwd", placement.cwd());
      arguments.set("skillNames", config.path("skills"));
      var daemonConfig = environment.getDaemonConfig();
      if (daemonConfig != null && daemonConfig.getBuiltinAgentsMdPath() != null) {
        arguments.put("builtinAgentsMdPath", daemonConfig.getBuiltinAgentsMdPath());
      }
      HostAgentContext context = read(id, arguments.toString());
      if (!context.missingSkillNames().isEmpty()) {
        log.debug(
            "Agent {} version {}: {} selected skills were not found in Environment {}",
            agent.agentId(),
            agent.version(),
            context.missingSkillNames().size(),
            id);
      }
      frozen =
          new Frozen(
              CurrentEnvironmentContext.selected(
                  id, environment.getName(), environment.getNote(), host),
              host == null ? null : host.architecture(),
              pluginNames,
              context);
    }
    parameters.set(FIELD, HarnessJson.STRICT.valueToTree(frozen));
    return new AgentSnapshot(
        agent.agentId(),
        agent.ownerId(),
        agent.version(),
        agent.driverId(),
        agent.settings(),
        parameters.toString());
  }

  private HostAgentContext read(EnvironmentId id, String arguments) {
    var descriptor = EnvironmentCapabilityCatalog.require(EnvironmentCapabilityIds.AGENT_CONTEXT);
    String invocation = UUID.randomUUID().toString();
    var request =
        new EnvironmentCapabilityExecutionRequest(
            descriptor,
            new EnvironmentCapabilityCall(invocation, arguments),
            descriptor.defaultTimeout());
    var terminal = new CompletableFuture<EnvironmentCapabilityResult>();
    var listener =
        new EnvironmentCapabilityExecutionListener() {
          @Override
          public void onPartial(EnvironmentCapabilityResult ignored) {}

          @Override
          public void onComplete(EnvironmentCapabilityResult result) {
            terminal.complete(result);
          }

          @Override
          public void onError(Throwable error) {
            terminal.completeExceptionally(error);
          }

          @Override
          public void onExitConfirmed() {}
        };
    long start = System.nanoTime();
    var handle = invoke(id, request, listener);
    EnvironmentCapabilityResult result;
    try {
      result =
          terminal.get(
              descriptor.defaultTimeout().toNanos() - (System.nanoTime() - start),
              TimeUnit.NANOSECONDS);
    } catch (TimeoutException timeout) {
      handle.terminate(EnvironmentCapabilityTerminationCause.TIMED_OUT);
      throw DomainException.unavailable(UNAVAILABLE, "Timed out reading Agent context");
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      handle.terminate(EnvironmentCapabilityTerminationCause.CANCELLED);
      throw DomainException.unavailable(UNAVAILABLE, "Interrupted while reading Agent context");
    } catch (ExecutionException failed) {
      throw DomainException.unavailable(UNAVAILABLE, FAILED, failed.getCause());
    }
    if (result.error()) {
      throw DomainException.unavailable(UNAVAILABLE, FAILED);
    }
    try {
      return HarnessJson.STRICT.readValue(result.detailsJson(), HostAgentContext.class);
    } catch (RuntimeException malformed) {
      throw DomainException.unavailable(UNAVAILABLE, FAILED, malformed);
    }
  }

  private EnvironmentCapabilityExecutionHandle invoke(
      EnvironmentId id,
      EnvironmentCapabilityExecutionRequest request,
      EnvironmentCapabilityExecutionListener listener) {
    try {
      return transport.invoke(id, request, listener);
    } catch (EnvironmentCapabilityUnavailableException
        | EnvironmentCapabilityBusyException
        | EnvironmentCapabilitySendUncertainException failed) {
      throw DomainException.unavailable(UNAVAILABLE, FAILED, failed);
    }
  }

  public static Frozen from(JsonNode parameters) {
    JsonNode node = parameters.get(FIELD);
    return node == null ? null : HarnessJson.STRICT.treeToValue(node, Frozen.class);
  }

  public record Frozen(
      CurrentEnvironmentContext environment,
      String architecture,
      List<String> pluginNames,
      HostAgentContext hostContext) {}
}
