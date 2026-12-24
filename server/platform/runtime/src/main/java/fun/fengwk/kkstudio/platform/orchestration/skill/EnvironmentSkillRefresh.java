package fun.fengwk.kkstudio.platform.orchestration.skill;

import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.annotation.Order;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentAccessQuery;
import fun.fengwk.kkstudio.platform.catalog.skill.SkillLibraryChanged;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostRoutes;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentSkillSync;
import fun.fengwk.kkstudio.platform.events.PlatformAccessRevokedEvent;
import fun.fengwk.kkstudio.platform.harness.access.SpaceRelations;

import java.util.Collection;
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
  private final AgentAccessQuery agents;
  private final JdbcClient jdbc;
  private final EnvironmentHostRoutes routes;
  private final EnvironmentSkillSync relay;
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
      SpaceRelations spaces,
      AgentAccessQuery agents,
      JdbcClient jdbc,
      EnvironmentHostRoutes routes,
      EnvironmentSkillSync relay) {
    this.spaces = spaces;
    this.agents = agents;
    this.jdbc = jdbc;
    this.routes = routes;
    this.relay = relay;
  }

  public void online(EnvironmentId environment) {
    schedule(Set.of(environment.value()), false);
  }

  @Order(10)
  @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
  public void changed(SkillLibraryChanged event) {
    resolve(
        () -> {
          var ids = new HashSet<>(ownedEnvironments(List.of(event.ownerUserId())));
          ids.addAll(spaces.memberEnvironments(event.ownerUserId()));
          ids.addAll(ownedEnvironments(spaces.sharedAgentSpaceMembers(event.ownerUserId())));
          return ids;
        },
        event.refreshInstalled());
  }

  @Order(10)
  @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
  public void sharing(SharingChanged event) {
    resolve(() -> ownedEnvironments(spaces.spaceMembers(event.spaceId())), false);
  }

  @Order(10)
  @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
  public void revoked(PlatformAccessRevokedEvent event) {
    switch (event) {
      case PlatformAccessRevokedEvent.AssetUnavailable asset -> {
        if (asset.type() == PlatformAccessRevokedEvent.AssetType.AGENT) {
          resolve(
              () -> {
                var ids = new HashSet<>(ownedEnvironments(List.of(asset.ownerId())));
                ids.addAll(spaces.memberEnvironments(asset.ownerId()));
                for (UUID spaceId : asset.sharedSpaceIds()) {
                  ids.addAll(ownedEnvironments(spaces.spaceMembers(spaceId)));
                }
                return ids;
              },
              false);
        }
      }
      case PlatformAccessRevokedEvent.AgentDelegationRemoved delegation -> resolve(
          () ->
              ownedEnvironments(
                  spaces.agentShareSpaceMembers(
                      agents.delegationAncestors(
                          delegation.ownerId(), delegation.parentAgentId()))),
          false);
      case PlatformAccessRevokedEvent.UserDisabled user -> resolve(
          () -> {
            var owned = ownedEnvironments(List.of(user.userId()));
            var ids = new HashSet<>(spaces.memberEnvironments(user.userId()));
            ids.addAll(ownedEnvironments(spaces.sharedAgentSpaceMembers(user.userId())));
            ids.removeAll(owned);
            return ids;
          },
          false);
      case PlatformAccessRevokedEvent.ScopeAccessChanged change -> resolve(
          () -> {
            var ids = new HashSet<>(ownedEnvironments(spaces.spaceMembers(change.scopeId())));
            if (change.removedMemberId() != null) {
              ids.addAll(ownedEnvironments(List.of(change.removedMemberId())));
            }
            return ids;
          },
          false);
    }
  }

  private Set<UUID> ownedEnvironments(Collection<UUID> owners) {
    if (owners.isEmpty()) {
      return Set.of();
    }
    return new HashSet<>(
        jdbc.sql(
                "select id from environment where owner_user_id in (:owners) and deleted_at is null")
            .param("owners", owners)
            .query(UUID.class)
            .list());
  }

  /**
   * Runs on the committing thread, before later listeners remove the shares that identify the
   * affected environments.
   */
  private void resolve(Supplier<Set<UUID>> affected, boolean refresh) {
    Set<UUID> ids;
    try {
      ids = affected.get();
    } catch (RuntimeException failure) {
      log.warn("Could not resolve environments for skill refresh", failure);
      return;
    }
    if (!ids.isEmpty()) {
      schedule(Set.copyOf(ids), refresh);
    }
  }

  private void schedule(Set<UUID> ids, boolean refresh) {
    try {
      executor.execute(
          () -> {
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
