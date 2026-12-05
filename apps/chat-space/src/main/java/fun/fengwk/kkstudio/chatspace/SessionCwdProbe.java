package fun.fengwk.kkstudio.chatspace;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;

import fun.fengwk.kkstudio.common.json.JsonValues;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityCall;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityCatalog;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityExecutionHandle;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityExecutionListener;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityExecutionRequest;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityIds;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityResult;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityTerminationCause;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityTransport;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityUnavailableException;
import fun.fengwk.kkstudio.platform.daemon.DaemonOperatingSystem;
import fun.fengwk.kkstudio.platform.daemon.DaemonWorkdirSyntax;

import java.time.Duration;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** Probes a Session working directory through the Environment filesystem capability. */
@Service
public class SessionCwdProbe {

  private static final Duration DEADLINE = Duration.ofSeconds(15);
  private static final String PROBE_GLOB = "*";
  private static final int PROBE_LIMIT = 1;

  public enum Outcome {
    VALID,
    OFFLINE,
    INVALID_CWD,
    FAILED
  }

  private final EnvironmentCapabilityTransport transport;

  public SessionCwdProbe(EnvironmentCapabilityTransport transport) {
    this.transport = Objects.requireNonNull(transport, "transport");
  }

  /**
   * Checks a candidate cwd without returning search results or daemon diagnostics.
   *
   * <p>Callers must authorize the Environment before probing. The remote call runs outside any
   * surrounding database transaction.
   */
  @Transactional(propagation = Propagation.NOT_SUPPORTED)
  public Outcome probe(EnvironmentId environmentId, String cwd) throws InterruptedException {
    Objects.requireNonNull(environmentId, "environmentId");
    if (cwd == null
        || (!DaemonWorkdirSyntax.isAbsolutePath(cwd, DaemonOperatingSystem.LINUX)
            && !DaemonWorkdirSyntax.isAbsolutePath(cwd, DaemonOperatingSystem.WINDOWS))) {
      return Outcome.INVALID_CWD;
    }

    UUID callId = UUID.randomUUID();
    var arguments = JsonNodeFactory.instance.objectNode();
    arguments.put("path", cwd);
    arguments.put("glob", PROBE_GLOB);
    arguments.put("limit", PROBE_LIMIT);
    var descriptor = EnvironmentCapabilityCatalog.require(EnvironmentCapabilityIds.FS_FIND_FILES);
    var request =
        new EnvironmentCapabilityExecutionRequest(
            descriptor,
            new EnvironmentCapabilityCall(callId.toString(), JsonValues.write(arguments)),
            DEADLINE);

    CompletableFuture<EnvironmentCapabilityResult> terminal = new CompletableFuture<>();
    EnvironmentCapabilityExecutionListener listener =
        new EnvironmentCapabilityExecutionListener() {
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

    long startedAt = System.nanoTime();
    EnvironmentCapabilityExecutionHandle handle;
    try {
      handle = transport.invoke(environmentId, request, listener);
    } catch (EnvironmentCapabilityUnavailableException offline) {
      return Outcome.OFFLINE;
    } catch (RuntimeException failed) {
      return Outcome.FAILED;
    }
    if (handle == null) {
      return Outcome.FAILED;
    }

    long remainingNanos = Math.max(0L, DEADLINE.toNanos() - (System.nanoTime() - startedAt));
    try {
      EnvironmentCapabilityResult result = terminal.get(remainingNanos, TimeUnit.NANOSECONDS);
      if (result == null || !callId.toString().equals(result.callId())) {
        return Outcome.FAILED;
      }
      return result.error() ? classifyErrorResult(result) : Outcome.VALID;
    } catch (TimeoutException timedOut) {
      handle.terminate(EnvironmentCapabilityTerminationCause.TIMED_OUT);
      return Outcome.FAILED;
    } catch (InterruptedException interrupted) {
      handle.terminate(EnvironmentCapabilityTerminationCause.CANCELLED);
      throw interrupted;
    } catch (ExecutionException failed) {
      return classifyFailure(failed.getCause());
    } catch (RuntimeException failed) {
      return Outcome.FAILED;
    }
  }

  private static Outcome classifyErrorResult(EnvironmentCapabilityResult result) {
    try {
      JsonNode codeNode = JsonValues.readTree(result.detailsJson()).get("code");
      if (codeNode != null && codeNode.isString()) {
        String code = codeNode.stringValue();
        if ("INVALID_ARGUMENT".equals(code) || "NOT_FOUND".equals(code)) {
          return Outcome.INVALID_CWD;
        }
      }
    } catch (IllegalArgumentException malformedDetails) {
      return Outcome.FAILED;
    }
    return Outcome.FAILED;
  }

  private static Outcome classifyFailure(Throwable failure) {
    return failure instanceof EnvironmentCapabilityUnavailableException
        ? Outcome.OFFLINE
        : Outcome.FAILED;
  }
}
