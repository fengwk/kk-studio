package fun.fengwk.kkstudio.platform.harness.local;

import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries.HostStamp;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries.RuntimeProbe;
import fun.fengwk.kkstudio.platform.environment.preparation.HostAgentContext;

import java.util.List;

/** Proves installed runtime capability, not the existence of any native session history. */
@Component
@Slf4j
public final class LocalTurnPreparation {
  private final EnvironmentHostQueries queries;

  public static boolean supportsPlatformSkills(String runtime) {
    return !"codebuddy".equals(runtime) && !"devin".equals(runtime);
  }

  public LocalTurnPreparation(EnvironmentHostQueries queries) {
    this.queries = queries;
  }

  public RuntimeProbe.Available probe(HostStamp stamp, String runtime) {
    return switch (queries.runtime(stamp, runtime)) {
      case RuntimeProbe.Available available -> available;
      case RuntimeProbe.Unsupported ignored -> throw DomainException.conflict(
          "LOCAL_RUNTIME_UNSUPPORTED",
          "Local runtime is not installed or supported on the selected Environment");
    };
  }

  /** Reads only selected skill metadata; native runtimes manage their own rules. */
  public HostAgentContext skills(HostStamp stamp, String cwd, List<String> skillNames) {
    if (skillNames.isEmpty()) {
      return HostAgentContext.EMPTY;
    }
    var context = queries.agentContext(stamp, cwd, skillNames, List.of(), true);
    if (!context.missingSkillNames().isEmpty()) {
      log.debug(
          "{} selected Local skills were not found in Environment {}",
          context.missingSkillNames().size(),
          stamp.environmentId());
    }
    // Local turns never receive host rules, even if a host returned them unexpectedly.
    return new HostAgentContext(context.skills(), List.of(), context.missingSkillNames());
  }
}
