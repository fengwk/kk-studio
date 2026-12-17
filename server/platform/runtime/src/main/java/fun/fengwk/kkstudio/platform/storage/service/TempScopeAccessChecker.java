package fun.fengwk.kkstudio.platform.storage.service;

import org.jspecify.annotations.Nullable;

import java.util.UUID;

/**
 * Product-agnostic authorization port checking whether an actor may use an Environment in a scope.
 */
public interface TempScopeAccessChecker {

  /** Returns whether {@code actor} may currently use {@code environment} within {@code scope}. */
  boolean canUseEnvironment(UUID actor, UUID environment, @Nullable UUID scope);
}
