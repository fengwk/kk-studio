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
   * Checks a candidate cwd without returning directory entries or daemon diagnostics.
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
    arguments.put("limit", PROBE_LIMIT);
    var descriptor = EnvironmentCapabilityCatalog.require(EnvironmentCapabilityIds.FS_READ);
    var request =
        new EnvironmentCapabilityExecutionRequest(
            descriptor,
            new EnvironmentCapabilityCall(callId.toString(), JsonValues.write(arguments)),
            DEADLINE,
            null,
            null,
            // fs.read requires an explicit image tier even though directories yield no images.
            "720P");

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
      return classifyResult(result);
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

  private static Outcome classifyResult(EnvironmentCapabilityResult result) {
    JsonNode details = JsonValues.readTree(result.detailsJson());
    if (!result.error()) {
      JsonNode kind = details.path("kind");
      return kind.isString() && "directory".equals(kind.stringValue())
          ? Outcome.VALID
          : Outcome.INVALID_CWD;
    }
    JsonNode codeNode = details.path("code");
    String code = codeNode.isString() ? codeNode.stringValue() : null;
    return "INVALID_ARGUMENT".equals(code) || "NOT_FOUND".equals(code)
        ? Outcome.INVALID_CWD
        : Outcome.FAILED;
  }

  private static Outcome classifyFailure(Throwable failure) {
    return failure instanceof EnvironmentCapabilityUnavailableException
        ? Outcome.OFFLINE
        : Outcome.FAILED;
  }
}
