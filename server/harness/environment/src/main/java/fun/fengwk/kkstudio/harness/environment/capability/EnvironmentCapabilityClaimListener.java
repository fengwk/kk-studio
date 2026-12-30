package fun.fengwk.kkstudio.harness.environment.capability;

import java.util.UUID;

/** Listener for a durably claimed process.exec job whose result can be recovered by a new claim. */
public interface EnvironmentCapabilityClaimListener extends EnvironmentCapabilityExecutionListener {

  UUID claimToken();

  /** Lock-free signal: this listener no longer owns result delivery. */
  boolean claimReleased();

  /** Called outside transport locks: an exit ACK may discard the remote result. */
  boolean readyToConfirmExit();
}
