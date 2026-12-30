package fun.fengwk.kkstudio.ide.browser;

import fun.fengwk.kkstudio.harness.environment.EnvironmentId;

/** Publishes that a physical browser connection ended after opening or resuming an IDE view. */
@FunctionalInterface
public interface IdeConnectionEndedPublisher {
  void publish(EnvironmentId environmentId, ConnectionIdentity identity);
}
