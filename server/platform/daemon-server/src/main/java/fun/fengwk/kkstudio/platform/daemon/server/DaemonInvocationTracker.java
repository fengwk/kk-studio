package fun.fengwk.kkstudio.platform.daemon.server;

import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityClaimListener;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityIds;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityUnavailableException;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/** 环境在途能力调用与已终结 tombstone 跟踪器：管理调用注册、终态原子迁移、LRU 墓碑淘汰与退出确认匹配。 */
final class DaemonInvocationTracker {

  static final int MAX_INVOCATION_TOMBSTONES = 1024;

  private final Object lock = new Object();
  private final Map<EnvironmentId, LinkedHashMap<String, ActiveInvocation>>
      invocationsByEnvironment = new HashMap<>();
  private final Map<EnvironmentId, LinkedHashMap<String, ExitConfirmation>> invocationTombstones =
      new HashMap<>();

  void register(ActiveInvocation active) {
    synchronized (lock) {
      LinkedHashMap<String, ActiveInvocation> invocations =
          invocationsByEnvironment.computeIfAbsent(
              active.environmentId, ignored -> new LinkedHashMap<>());
      if (invocations.containsKey(active.invocationId)
          || hasTombstoneLocked(active.environmentId, active.invocationId)) {
        throw new IllegalArgumentException(
            "invocationId is already active for environment "
                + active.environmentId
                + ": "
                + active.invocationId);
      }
      invocations.put(active.invocationId, active);
    }
  }

  /** Only a fresh ShellJob claim may replace a relinquished listener, even during exit delivery. */
  void registerAttach(ActiveInvocation active) {
    synchronized (lock) {
      ActiveInvocation previous =
          registeredInvocationLocked(active.environmentId, active.invocationId);
      ExitConfirmation retained =
          previous == null
              ? tombstoneLocked(active.environmentId, active.invocationId)
              : previous.exitConfirmation;
      if (active.listener instanceof EnvironmentCapabilityClaimListener next) {
        if (next.claimReleased()
            || (retained != null && !canReplaceClaim(active, retained, next))) {
          throw new EnvironmentCapabilityUnavailableException(
              "cannot reattach shell job " + active.invocationId);
        }
      } else if (previous != null || (retained != null && retained.claimed)) {
        throw new IllegalArgumentException(
            "invocationId is already active or confirming exit for environment "
                + active.environmentId
                + ": "
                + active.invocationId);
      }
      if (previous != null) {
        previous.markTerminal();
      }
      removeTombstoneLocked(active.environmentId, active.invocationId);
      invocationsByEnvironment
          .computeIfAbsent(active.environmentId, ignored -> new LinkedHashMap<>())
          .put(active.invocationId, active);
    }
  }

  private static boolean canReplaceClaim(
      ActiveInvocation active, ExitConfirmation retained, EnvironmentCapabilityClaimListener next) {
    return active.capability.equals(EnvironmentCapabilityIds.PROCESS_EXEC.value())
        && active.capability.equals(retained.capability)
        && active.daemonInstanceId.equals(retained.daemonInstanceId)
        && retained.listener instanceof EnvironmentCapabilityClaimListener old
        && !next.claimToken().equals(old.claimToken())
        && old.claimReleased();
  }

  private ExitConfirmation tombstoneLocked(EnvironmentId environmentId, String invocationId) {
    LinkedHashMap<String, ExitConfirmation> tombstones = invocationTombstones.get(environmentId);
    return tombstones == null ? null : tombstones.get(invocationId);
  }

  private void removeTombstoneLocked(EnvironmentId environmentId, String invocationId) {
    LinkedHashMap<String, ExitConfirmation> tombstones = invocationTombstones.get(environmentId);
    if (tombstones != null) {
      tombstones.remove(invocationId);
      if (tombstones.isEmpty()) {
        invocationTombstones.remove(environmentId);
      }
    }
  }

  boolean unregister(ActiveInvocation active) {
    synchronized (lock) {
      LinkedHashMap<String, ActiveInvocation> invocations =
          invocationsByEnvironment.get(active.environmentId);
      if (invocations == null || !invocations.remove(active.invocationId, active)) {
        return false;
      }
      if (invocations.isEmpty()) {
        invocationsByEnvironment.remove(active.environmentId);
      }
      return true;
    }
  }

  /**
   * 调用方放弃一个在途调用：在同一把锁内注销、标记终态并写入 tombstone。
   *
   * <p>原子迁移保证与之竞争的远端终态帧要么先拿到调用并成为唯一终态，要么看到 tombstone 而被忽略，不会被判为未知调用。
   *
   * @return 本次调用完成了迁移时为 {@code true}；调用已由其他路径终结时为 {@code false}
   */
  boolean retire(ActiveInvocation active) {
    synchronized (lock) {
      if (registeredInvocationLocked(active.environmentId, active.invocationId) != active) {
        return false;
      }
      takeRegisteredLocked(active.environmentId, active.invocationId);
      addTombstoneLocked(active);
      return true;
    }
  }

  private ActiveInvocation takeRegisteredLocked(EnvironmentId environmentId, String invocationId) {
    LinkedHashMap<String, ActiveInvocation> invocations =
        invocationsByEnvironment.get(environmentId);
    if (invocations == null) {
      return null;
    }
    ActiveInvocation active = invocations.remove(invocationId);
    if (active == null) {
      return null;
    }
    if (invocations.isEmpty()) {
      invocationsByEnvironment.remove(environmentId);
    }
    active.markTerminal();
    return active;
  }

  ActiveInvocation callbackTarget(EnvironmentId environmentId, String invocationId) {
    synchronized (lock) {
      ActiveInvocation active = registeredInvocationLocked(environmentId, invocationId);
      if (active != null) {
        return active;
      }
      return null;
    }
  }

  ActiveInvocation takeTerminalTarget(EnvironmentId environmentId, String invocationId) {
    synchronized (lock) {
      ActiveInvocation active = takeRegisteredLocked(environmentId, invocationId);
      if (active != null) {
        addTombstoneLocked(active);
        return active;
      }
      return null;
    }
  }

  private void addTombstoneLocked(ActiveInvocation active) {
    LinkedHashMap<String, ExitConfirmation> tombstones =
        invocationTombstones.computeIfAbsent(
            active.environmentId, ignored -> new LinkedHashMap<>());
    ExitConfirmation retained = active.exitConfirmation;
    tombstones.put(active.invocationId, retained);
    trimTombstonesLocked(tombstones, null);
  }

  private static void trimTombstonesLocked(
      LinkedHashMap<String, ExitConfirmation> tombstones, ExitConfirmation protectedConfirmation) {
    while (tombstones.size() > MAX_INVOCATION_TOMBSTONES
        && evictOneTombstoneLocked(tombstones, protectedConfirmation)) {}
  }

  private static boolean evictOneTombstoneLocked(
      LinkedHashMap<String, ExitConfirmation> tombstones, ExitConfirmation protectedConfirmation) {
    Iterator<ExitConfirmation> retained = tombstones.values().iterator();
    while (retained.hasNext()) {
      ExitConfirmation confirmation = retained.next();
      if (confirmation != protectedConfirmation
          && confirmation.delivered
          && !confirmation.claimed) {
        retained.remove();
        return true;
      }
    }
    // Keep the tombstone table bounded even if every retained callback is currently claimed.
    Iterator<ExitConfirmation> oldest = tombstones.values().iterator();
    while (oldest.hasNext()) {
      ExitConfirmation confirmation = oldest.next();
      if (confirmation != protectedConfirmation) {
        oldest.remove();
        return true;
      }
    }
    return false;
  }

  ActiveInvocation registeredInvocation(EnvironmentId environmentId, String invocationId) {
    synchronized (lock) {
      return registeredInvocationLocked(environmentId, invocationId);
    }
  }

  private ActiveInvocation registeredInvocationLocked(
      EnvironmentId environmentId, String invocationId) {
    LinkedHashMap<String, ActiveInvocation> invocations =
        invocationsByEnvironment.get(environmentId);
    return invocations == null ? null : invocations.get(invocationId);
  }

  boolean hasTombstone(EnvironmentId environmentId, String invocationId) {
    synchronized (lock) {
      return hasTombstoneLocked(environmentId, invocationId);
    }
  }

  private boolean hasTombstoneLocked(EnvironmentId environmentId, String invocationId) {
    LinkedHashMap<String, ExitConfirmation> tombstones = invocationTombstones.get(environmentId);
    return tombstones != null && tombstones.containsKey(invocationId);
  }

  List<ActiveInvocation> activeInvocations(EnvironmentId environmentId) {
    synchronized (lock) {
      LinkedHashMap<String, ActiveInvocation> invocations =
          invocationsByEnvironment.get(environmentId);
      return invocations == null ? List.of() : List.copyOf(invocations.values());
    }
  }

  int activeInvocationCount(EnvironmentId environmentId) {
    synchronized (lock) {
      LinkedHashMap<String, ActiveInvocation> invocations =
          invocationsByEnvironment.get(environmentId);
      return invocations == null ? 0 : invocations.size();
    }
  }

  List<ActiveInvocation> takeAbandonedInvocations(EnvironmentId environmentId) {
    List<ActiveInvocation> abandoned = new ArrayList<>();
    synchronized (lock) {
      LinkedHashMap<String, ActiveInvocation> invocations =
          invocationsByEnvironment.remove(environmentId);
      if (invocations != null) {
        for (ActiveInvocation active : invocations.values()) {
          active.markTerminal();
          addTombstoneLocked(active);
          abandoned.add(active);
        }
      }
    }
    return abandoned;
  }

  Optional<ExitConfirmation> claimExitConfirmation(
      EnvironmentId environmentId, String invocationId, String daemonInstanceId) {
    synchronized (lock) {
      ActiveInvocation active = registeredInvocationLocked(environmentId, invocationId);
      if (active != null) {
        if (!active.daemonInstanceId.equals(daemonInstanceId)) {
          return Optional.empty();
        }
        if (active.exitConfirmation.claim()) {
          return Optional.of(active.exitConfirmation);
        }
        return Optional.empty();
      }
      LinkedHashMap<String, ExitConfirmation> tombstones = invocationTombstones.get(environmentId);
      if (tombstones != null) {
        ExitConfirmation confirmation = tombstones.get(invocationId);
        if (confirmation != null
            && confirmation.daemonInstanceId.equals(daemonInstanceId)
            && confirmation.claim()) {
          return Optional.of(confirmation);
        }
      }
      return Optional.empty();
    }
  }

  boolean completeExitConfirmation(
      EnvironmentId environmentId,
      String invocationId,
      ExitConfirmation confirmation,
      boolean succeeded) {
    synchronized (lock) {
      ActiveInvocation active = registeredInvocationLocked(environmentId, invocationId);
      if (active != null && active.exitConfirmation == confirmation) {
        confirmation.complete(succeeded);
        return true;
      }
      LinkedHashMap<String, ExitConfirmation> tombstones = invocationTombstones.get(environmentId);
      if (tombstones != null && tombstones.get(invocationId) == confirmation) {
        confirmation.complete(succeeded);
        // Refresh recency and trim any temporary overflow after an in-flight claim is released.
        tombstones.remove(invocationId);
        tombstones.put(invocationId, confirmation);
        trimTombstonesLocked(tombstones, confirmation);
        return true;
      }
      return false;
    }
  }

  boolean hasDeliveredExitConfirmation(
      EnvironmentId environmentId, String invocationId, String daemonInstanceId) {
    synchronized (lock) {
      ActiveInvocation active = registeredInvocationLocked(environmentId, invocationId);
      if (active != null) {
        return active.daemonInstanceId.equals(daemonInstanceId)
            && active.exitConfirmation.delivered;
      }
      LinkedHashMap<String, ExitConfirmation> tombstones = invocationTombstones.get(environmentId);
      ExitConfirmation confirmation = tombstones == null ? null : tombstones.get(invocationId);
      return confirmation != null
          && confirmation.daemonInstanceId.equals(daemonInstanceId)
          && confirmation.delivered;
    }
  }

  boolean isKnown(EnvironmentId environmentId, String invocationId) {
    synchronized (lock) {
      return registeredInvocationLocked(environmentId, invocationId) != null
          || hasTombstoneLocked(environmentId, invocationId);
    }
  }

  String knownCapability(EnvironmentId environmentId, String invocationId) {
    synchronized (lock) {
      ActiveInvocation active = registeredInvocationLocked(environmentId, invocationId);
      ExitConfirmation confirmation =
          active == null ? tombstoneLocked(environmentId, invocationId) : active.exitConfirmation;
      return confirmation == null ? null : confirmation.capability;
    }
  }

  List<String> pendingExitConfirmations(
      EnvironmentId environmentId, String daemonInstanceId, Set<String> enabled) {
    List<String> pending = new ArrayList<>();
    synchronized (lock) {
      LinkedHashMap<String, ExitConfirmation> tombstones = invocationTombstones.get(environmentId);
      if (tombstones == null) {
        return List.of();
      }
      for (Map.Entry<String, ExitConfirmation> entry : tombstones.entrySet()) {
        ExitConfirmation confirmation = entry.getValue();
        if (!confirmation.delivered
            && confirmation.daemonInstanceId.equals(daemonInstanceId)
            && enabled.contains(confirmation.capability)) {
          pending.add(entry.getKey());
        }
      }
    }
    return pending;
  }

  boolean isActive(ActiveInvocation active) {
    if (active.isTerminal()) {
      return false;
    }
    return registeredInvocation(active.environmentId, active.invocationId) == active;
  }
}
