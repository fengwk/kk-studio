package fun.fengwk.kkstudio.harness.model.provider;

import java.io.IOException;

/** The selected system proxy prevents the required pinned direct route before any HTTP send. */
public final class OutboundProxyConflictException extends IOException {
  public static final String DIAGNOSTIC =
      "The system HTTP proxy is selected, but this request requires a direct connection to a"
          + " pinned destination. Add the destination host to backendNetwork.noProxyHosts and retry.";

  public OutboundProxyConflictException() {
    super(DIAGNOSTIC);
  }
}
