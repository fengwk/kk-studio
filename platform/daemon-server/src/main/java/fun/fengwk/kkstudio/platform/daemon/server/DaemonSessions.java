package fun.fengwk.kkstudio.platform.daemon.server;

import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.platform.daemon.ide.EnvironmentIdeStream;

import java.util.Optional;
import java.util.UUID;

/** Business boundary between a Noise transport and the environment session inventory. */
public interface DaemonSessions {
  Optional<UUID> routeGeneration(EnvironmentId environmentId);

  DaemonAdmission admit(DaemonRegistration registration, Runnable closeTransport);

  void abandon(DaemonAdmission.Admitted admitted);

  DaemonSession open(
      DaemonAdmission.Admitted admitted, DaemonControlChannel control, EnvironmentIdeStream ide);
}
