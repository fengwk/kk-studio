package fun.fengwk.kkstudio.studio;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.SmartLifecycle;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

import fun.fengwk.kkstudio.platform.events.PlatformAccessRevokedEvent.AssetType;
import fun.fengwk.kkstudio.platform.events.PlatformAccessRevokedEvent.AssetUnavailable;
import fun.fengwk.kkstudio.platform.orchestration.SpaceDirectoryInputs;

import java.lang.System.Logger;
import java.lang.System.Logger.Level;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/** Repairs persistent dependencies independently of best-effort post-commit delivery. */
@Component
@ConditionalOnProperty(
    prefix = "kk-studio.harness.runtime",
    name = "workers-enabled",
    havingValue = "true")
final class ChatSpaceAssetReconciliation implements SmartLifecycle {
  private static final Logger LOGGER =
      System.getLogger(ChatSpaceAssetReconciliation.class.getName());
  private static final int PAGE = 128;
  private final ScheduledExecutorService timer;
  private ScheduledFuture<?> task;
  private final JdbcClient jdbc;
  private final SpaceDirectoryInputs assets;
  private final ChatSpaceRevocations revocations;
  private long scheduleCursor;

  @Bean(destroyMethod = "shutdown")
  static ScheduledExecutorService chatSpaceReconciliationTimer() {
    return Executors.newSingleThreadScheduledExecutor(
        Thread.ofPlatform().daemon().name("chat-space-asset-reconciliation").factory());
  }

  ChatSpaceAssetReconciliation(
      JdbcClient jdbc,
      SpaceDirectoryInputs assets,
      ChatSpaceRevocations revocations,
      ScheduledExecutorService chatSpaceReconciliationTimer) {
    this.timer = chatSpaceReconciliationTimer;
    this.jdbc = jdbc;
    this.assets = assets;
    this.revocations = revocations;
  }

  @Override
  public synchronized void start() {
    if (!isRunning()) {
      task = timer.scheduleWithFixedDelay(this::tick, 1, 1, TimeUnit.MINUTES);
    }
  }

  private synchronized void tick() {
    if (isRunning()) {
      try {
        sweep();
      } catch (RuntimeException failure) {
        LOGGER.log(Level.WARNING, "ChatSpace asset reconciliation failed", failure);
      }
    }
  }

  @Override
  public synchronized void stop() {
    if (task != null) {
      task.cancel(false);
      task = null;
    }
  }

  @Override
  public synchronized boolean isRunning() {
    return task != null && !task.isDone();
  }

  private record Dependency(long id, long agentId, long environmentId) {}

  // Only enabled schedules are Studio dependencies; direct shares belong to Platform.
  synchronized void sweep() {
    List<Dependency> schedules =
        jdbc.sql(
                """
        select s.id, s.agent_id, coalesce(s.environment_id, p.environment_id) as environment_id
        from schedule s left join space_session p on p.session_id=s.session_id
        where s.enabled and s.id > :cursor order by s.id limit :size
        """)
            .param("cursor", scheduleCursor)
            .param("size", PAGE)
            .query(Dependency.class)
            .list();
    scheduleCursor = schedules.size() == PAGE ? schedules.getLast().id() : 0;
    Set<Long> agentIds = new HashSet<>();
    Set<Long> environmentIds = new HashSet<>();
    for (Dependency schedule : schedules) {
      agentIds.add(schedule.agentId());
      environmentIds.add(schedule.environmentId());
    }
    reconcile(AssetType.AGENT, agentIds);
    reconcile(AssetType.ENVIRONMENT, environmentIds);
  }

  private void reconcile(AssetType type, Set<Long> ids) {
    for (var asset : assets.deletedAssets(type, ids)) {
      try {
        revocations.reconcileAsset(new AssetUnavailable(type, asset.id(), asset.ownerId()));
      } catch (RuntimeException failure) {
        LOGGER.log(
            Level.WARNING,
            "ChatSpace reconciliation failed for " + type + " " + asset.id(),
            failure);
      }
    }
  }
}
