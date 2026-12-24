package fun.fengwk.kkstudio.harness.spi;

import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.tool.ToolInvocationError;

import java.util.Optional;

/**
 * Rechecks tool permission against the current Agent before execution starts.
 *
 * <p>The check runs in the prepare transaction, reads current authorization facts, and never
 * executes the tool or mutates durable state. A denial becomes an ordinary failed tool result so
 * the model can continue.
 */
@FunctionalInterface
public interface ToolExecutionAuthorization {

  /**
   * Returns a denial error when the tool is no longer allowed for this execution, otherwise empty.
   */
  Optional<ToolInvocationError> check(TurnIdentity identity, ToolInvocationRequest request);
}
