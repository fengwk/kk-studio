package fun.fengwk.kkstudio.platform.environment.preparation;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.platform.daemon.protocol.LocalInventoryResult;
import fun.fengwk.kkstudio.platform.daemon.protocol.LocalModelList;
import fun.fengwk.kkstudio.platform.environment.dto.EnvironmentLocalRuntimeDTO;

import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/** Narrow, read-only queries against the current READY host for an Environment. */
public interface EnvironmentHostQueries {

  String HOST_PREPARATION_UNAVAILABLE = "HOST_PREPARATION_UNAVAILABLE";
  String HOST_PREPARATION_STALE = "HOST_PREPARATION_STALE";

  /** Immutable evidence identity; host facts belong to one daemon process instance. */
  record HostStamp(EnvironmentId environmentId, UUID daemonInstanceId) {
    public HostStamp {
      Objects.requireNonNull(environmentId, "environmentId");
      Objects.requireNonNull(daemonInstanceId, "daemonInstanceId");
    }
  }

  enum DirectoryUse {
    SESSION_CREATE,
    FORK
  }

  sealed interface RuntimeProbe permits RuntimeProbe.Available, RuntimeProbe.Unsupported {
    record Available(
        String version,
        boolean answer,
        boolean approvals,
        boolean compact,
        boolean nativeAgent,
        String steer)
        implements RuntimeProbe {}

    record Unsupported() implements RuntimeProbe {}
  }

  /** Resolve a current READY host, or empty when the Environment has no READY route. */
  Optional<HostStamp> ready(EnvironmentId environmentId);

  /** Fail if the stamp no longer identifies the same live READY Daemon instance. */
  void requireCurrent(HostStamp stamp);

  /** Probe a logical cwd using the fixed request profile for its caller. */
  boolean directory(HostStamp stamp, String cwd, DirectoryUse use);

  /** Browse only the immediate child directories; never read file contents. */
  HostDirectoryPage directories(HostStamp stamp, HostDirectoryQuery input);

  /**
   * Read the selected installed skills, plus the project's own skills when useProjectSkills is
   * true, and rules only when skillsOnly is false.
   */
  HostAgentContext agentContext(
      HostStamp stamp,
      String cwd,
      List<UUID> skillIds,
      List<String> builtinAgentsMdPaths,
      boolean skillsOnly,
      boolean useProjectSkills);

  /** Probe a runtime; explicit unsupported is distinct from host/query unavailability. */
  RuntimeProbe runtime(HostStamp stamp, String runtime);

  /** List a runtime's current models in the Session working directory. */
  LocalModelList localModels(HostStamp stamp, String runtime, String cwd);

  /** Read one native inventory kind in the Session working directory. */
  LocalInventoryResult inventory(HostStamp stamp, String runtime, String cwd, String kind);

  /** Probe every supported Local runtime on the stamped host in stable order. */
  List<EnvironmentLocalRuntimeDTO> localRuntimes(HostStamp stamp);

  static DomainException unavailable(String detail) {
    return DomainException.unavailable(HOST_PREPARATION_UNAVAILABLE, detail);
  }

  static DomainException unavailable(String detail, Throwable cause) {
    return DomainException.unavailable(HOST_PREPARATION_UNAVAILABLE, detail, cause);
  }

  static DomainException stale(String detail) {
    return DomainException.conflict(HOST_PREPARATION_STALE, detail);
  }
}
