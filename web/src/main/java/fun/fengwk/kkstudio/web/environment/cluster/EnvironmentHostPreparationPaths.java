package fun.fengwk.kkstudio.web.environment.cluster;

import java.util.UUID;

/** Fixed single-hop internal paths for the three host-preparation queries. */
final class EnvironmentHostPreparationPaths {

  static final String PREFIX = EnvironmentInternalPaths.PREFIX;

  private EnvironmentHostPreparationPaths() {}

  static String path(UUID environmentId, UUID daemonInstanceId, String operation) {
    return PREFIX + "/" + environmentId + "/host-preparation/" + daemonInstanceId + "/" + operation;
  }
}
