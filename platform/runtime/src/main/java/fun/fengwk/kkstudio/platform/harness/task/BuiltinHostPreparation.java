package fun.fengwk.kkstudio.platform.harness.task;

import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.api.TurnIdentity.AgentSnapshot;
import fun.fengwk.kkstudio.harness.api.TurnIdentity.Placement;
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

import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** Reads the host exactly once before admission. Only the verified snapshot is persisted. */
@Component
@Slf4j
public class BuiltinHostPreparation {
  private static final String UNAVAILABLE = "AGENT_CONTEXT_UNAVAILABLE";
  private static final String FAILED = "Could not read Agent context from the selected Environment";

  private final EnvironmentCapabilityTransport transport;

  public BuiltinHostPreparation(EnvironmentCapabilityTransport transport) {
    this.transport = transport;
  }

  HostAgentContext read(
      AgentSnapshot agent, Placement placement, JsonNode skillNames, String builtinAgentsMdPath) {
    EnvironmentId id = EnvironmentId.of(placement.environmentId());
    var arguments = HarnessJson.STRICT.createObjectNode().put("cwd", placement.cwd());
    arguments.set("skillNames", skillNames);
    if (builtinAgentsMdPath != null) {
      arguments.put("builtinAgentsMdPath", builtinAgentsMdPath);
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
    return context;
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
}
