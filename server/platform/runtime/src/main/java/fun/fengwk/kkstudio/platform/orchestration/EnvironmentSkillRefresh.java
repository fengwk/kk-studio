package fun.fengwk.kkstudio.platform.orchestration;

import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.platform.catalog.skill.SkillLibraryChanged;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostRoutes;
import fun.fengwk.kkstudio.platform.events.PlatformAccessRevokedEvent;
import fun.fengwk.kkstudio.platform.orchestration.relay.SkillRelay;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/** Best-effort hints only. A new turn always synchronizes its own selection. */
@Component
@Slf4j
public class EnvironmentSkillRefresh {
  public record SharingChanged(UUID spaceId) {}

  private final SpaceRelations spaces;
  private final JdbcClient jdbc;
  private final EnvironmentHostRoutes routes;
  private final SkillRelay relay;
  // Slow uploads must not block the access revocation dispatcher or the Mux reader.
  private final ExecutorService executor =
      new ThreadPoolExecutor(
          2,
          2,
          0,
          TimeUnit.SECONDS,
          new ArrayBlockingQueue<>(256),
          Thread.ofVirtual().name("skill-refresh-", 0).factory());

  public EnvironmentSkillRefresh(
      SpaceRelations spaces, JdbcClient jdbc, EnvironmentHostRoutes routes, SkillRelay relay) {
    this.spaces = spaces;
    this.jdbc = jdbc;
    this.routes = routes;
    this.relay = relay;
  }

  public void online(EnvironmentId environment) {
    schedule(() -> Set.of(environment.value()), false);
  }

  @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
  public void changed(SkillLibraryChanged event) {
    schedule(() -> ownerEnvironments(event.ownerUserId()), event.refreshInstalled());
  }

  @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
  public void sharing(SharingChanged event) {
    schedule(() -> Set.copyOf(spaces.spaceEnvironments(event.spaceId())), false);
  }

  @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
  public void revoked(PlatformAccessRevokedEvent event) {
    switch (event) {
      case PlatformAccessRevokedEvent.AssetUnavailable asset -> {
        if (asset.type() == PlatformAccessRevokedEvent.AssetType.AGENT) {
          schedule(() -> ownerEnvironments(asset.ownerId()), false);
        }
      }
      case PlatformAccessRevokedEvent.UserDisabled user -> schedule(
          () -> ownerEnvironments(user.userId()), false);
      case PlatformAccessRevokedEvent.ScopeAccessChanged change -> schedule(
          () -> {
            var ids = new HashSet<>(change.revokedEnvironmentIds());
            ids.addAll(spaces.spaceEnvironments(change.scopeId()));
            return ids;
          },
          false);
      case PlatformAccessRevokedEvent.AgentDelegationRemoved ignored -> {}
    }
  }

  private Set<UUID> ownerEnvironments(UUID owner) {
    var ids = new HashSet<>(spaces.memberEnvironments(owner));
    ids.addAll(
        jdbc.sql("select id from environment where owner_user_id=:owner and deleted_at is null")
            .param("owner", owner)
            .query(UUID.class)
            .list());
    return ids;
  }

  private void schedule(Supplier<Set<UUID>> affected, boolean refresh) {
    try {
      executor.execute(
          () -> {
            Set<UUID> ids;
            try {
              ids = affected.get();
            } catch (RuntimeException failure) {
              log.warn("Could not resolve environments for skill refresh", failure);
              return;
            }
            for (UUID id : ids) {
              try {
                routes
                    .ready(EnvironmentId.of(id))
                    .ifPresent(stamp -> relay.sync(stamp, List.of(), refresh));
              } catch (RuntimeException failure) {
                log.warn(
                    "Skill refresh failed for environment {}: {}",
                    id,
                    failure.getClass().getSimpleName());
              }
            }
          });
    } catch (RejectedExecutionException busy) {
      log.warn("Skill refresh queue is unavailable");
    }
  }

  @PreDestroy
  public void close() {
    executor.shutdownNow();
  }
}
