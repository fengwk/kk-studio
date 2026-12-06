package fun.fengwk.kkstudio.platform.orchestration;

import org.springframework.stereotype.Component;
import tools.jackson.databind.node.JsonNodeFactory;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.json.JsonValues;
import fun.fengwk.kkstudio.common.result.ResultContent;
import fun.fengwk.kkstudio.common.result.TextResultContent;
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
import fun.fengwk.kkstudio.platform.daemon.DaemonWorkdirSyntax;
import fun.fengwk.kkstudio.platform.environment.registry.EnvironmentConnection;
import fun.fengwk.kkstudio.platform.environment.registry.EnvironmentRegistry;
import fun.fengwk.kkstudio.platform.environment.registry.LiveEnvironmentStatus;
import fun.fengwk.kkstudio.platform.settings.SystemSettingsSnapshot;

import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Pattern;

/**
 * Performs a bounded, read-only check that a requested session placement names a directory on its
 * Daemon.
 */
@Component
public final class SessionDirectoryProbe {

  private static final Duration PROBE_TIMEOUT = Duration.ofSeconds(10);
  private static final int EMPTY_DIRECTORY_OFFSET = Integer.MAX_VALUE;
  private static final Pattern DIRECTORY_RESULT =
      Pattern.compile(
          "path: [^\\r\\n]+\\nkind: directory\\n\\n\\[Showing 0 entries of [0-9]+\\.\\]");

  private final EnvironmentRegistry registry;
  private final EnvironmentCapabilityTransport transport;
  private final Clock clock;
  private final SystemSettingsSnapshot settingsSnapshot;

  public SessionDirectoryProbe(
      EnvironmentRegistry registry,
      EnvironmentCapabilityTransport transport,
      Clock clock,
      SystemSettingsSnapshot settingsSnapshot) {
    this.registry = Objects.requireNonNull(registry, "registry");
    this.transport = Objects.requireNonNull(transport, "transport");
    this.clock = Objects.requireNonNull(clock, "clock");
    this.settingsSnapshot = Objects.requireNonNull(settingsSnapshot, "settingsSnapshot");
  }

  /**
   * Requires {@code cwd} to exist as a directory on the specified live Environment.
   *
   * <p>The authenticated Daemon {@code fs.read} call requests a page past the end of the directory.
   * It checks the Daemon's directory-result shape, never returning the result body to the caller.
   *
   * @throws DomainException if the Environment is not READY, the path is not absolute for its OS,
   *     the remote path is not a directory, or the probe cannot complete successfully
   */
  public void requireDirectory(UUID environmentId, String cwd) {
    EnvironmentId target = EnvironmentId.of(Objects.requireNonNull(environmentId, "environmentId"));
    EnvironmentConnection connection =
        registry
            .find(target)
            .filter(value -> value.status() == LiveEnvironmentStatus.READY)
            .filter(value -> value.isReady(clock.instant(), null))
            .orElseThrow(() -> DomainException.inUse("environment", "Environment is not READY"));

    try {
      DaemonWorkdirSyntax.requireAbsolute(
          cwd, connection.readyMetadata().hostInfo().operatingSystem());
    } catch (IllegalArgumentException invalidPath) {
      throw DomainException.validation("cwd", "Expected an absolute host directory");
    }

    UUID callId = UUID.randomUUID();
    var arguments = JsonNodeFactory.instance.objectNode();
    arguments.put("path", cwd);
    arguments.put("offset", EMPTY_DIRECTORY_OFFSET);
    arguments.put("limit", 1);
    EnvironmentCapabilityExecutionRequest request =
        new EnvironmentCapabilityExecutionRequest(
            EnvironmentCapabilityCatalog.require(EnvironmentCapabilityIds.FS_READ),
            new EnvironmentCapabilityCall(callId.toString(), JsonValues.write(arguments)),
            PROBE_TIMEOUT,
            null,
            null,
            settingsSnapshot.get().storageMedia().imageTier().wireName());

    CompletableFuture<EnvironmentCapabilityResult> terminal = new CompletableFuture<>();
    EnvironmentCapabilityExecutionListener listener =
        new EnvironmentCapabilityExecutionListener() {
          @Override
          public void onPartial(EnvironmentCapabilityResult partial) {
            // The probe only needs its terminal response.
          }

          @Override
          public void onComplete(EnvironmentCapabilityResult result) {
            terminal.complete(result);
          }

          @Override
          public void onError(Throwable error) {
            terminal.completeExceptionally(error);
          }

          @Override
          public void onExitConfirmed() {
            // No persistent invocation record is owned by this standalone probe.
          }
        };

    EnvironmentCapabilityExecutionHandle handle;
    try {
      handle = transport.invoke(target, request, listener);
    } catch (EnvironmentCapabilityUnavailableException unavailable) {
      throw DomainException.inUse("environment", "Environment is not available");
    }
    if (handle == null) {
      throw DomainException.inUse("environment", "Directory check could not be started");
    }

    EnvironmentCapabilityResult result;
    try {
      result = terminal.get(PROBE_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
    } catch (TimeoutException timeout) {
      handle.terminate(EnvironmentCapabilityTerminationCause.TIMED_OUT);
      throw DomainException.inUse("environment", "Directory check timed out");
    } catch (InterruptedException interrupted) {
      handle.terminate(EnvironmentCapabilityTerminationCause.CANCELLED);
      Thread.currentThread().interrupt();
      throw DomainException.inUse("environment", "Directory check was interrupted");
    } catch (ExecutionException failed) {
      throw DomainException.validation("cwd", "Expected an existing readable directory");
    }

    if (result == null
        || !callId.toString().equals(result.callId())
        || result.error()
        || !hasDirectoryHeader(result.contents())) {
      throw DomainException.validation("cwd", "Expected an existing readable directory");
    }
  }

  /**
   * Directory reads have a Daemon-generated kind header; regular-file headers use range metadata
   * instead.
   */
  private static boolean hasDirectoryHeader(List<ResultContent> contents) {
    if (contents.size() != 1 || !(contents.getFirst() instanceof TextResultContent text)) {
      return false;
    }
    return DIRECTORY_RESULT.matcher(text.text()).matches();
  }
}
