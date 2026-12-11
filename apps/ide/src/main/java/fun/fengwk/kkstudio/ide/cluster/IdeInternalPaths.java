package fun.fengwk.kkstudio.ide.cluster;

import fun.fengwk.kkstudio.harness.environment.EnvironmentId;

/** Retained IDE data-plane route prefix and the RPC metadata size bound. */
public final class IdeInternalPaths {

  public static final String INTERNAL_IDE_PREFIX = "/internal/ide/environments";
  public static final int MAX_METADATA_BODY_BYTES = 16 * 1024;

  private IdeInternalPaths() {}

  /** Prefix shared by the gateway-hosted IDE streaming data plane. */
  public static String environmentPrefix(EnvironmentId environmentId) {
    return INTERNAL_IDE_PREFIX + "/" + environmentId;
  }
}
