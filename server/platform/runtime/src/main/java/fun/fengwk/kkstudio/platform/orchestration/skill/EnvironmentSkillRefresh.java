package fun.fengwk.kkstudio.platform.orchestration.skill;

import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionalEventListener;

import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.platform.catalog.skill.SkillLibraryChanged;
import fun.fengwk.kkstudio.platform.environment.EnvironmentService;
import fun.fengwk.kkstudio.platform.environment.EnvironmentService.SkillPackagesChanged;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostRoutes;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentSkillSync;

import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

@Component
@RequiredArgsConstructor
@Slf4j
public class EnvironmentSkillRefresh {
  private final EnvironmentService environments;
  private final EnvironmentHostRoutes routes;
  private final EnvironmentSkillSync relay;
  private final ExecutorService executor =
      new ThreadPoolExecutor(
          2,
          2,
          0,
          TimeUnit.SECONDS,
          new ArrayBlockingQueue<>(256),
          Thread.ofVirtual().name("skill-refresh-", 0).factory());

  /** Version and configuration notification must commit or roll back with the package. */
  @EventListener
  public void changed(SkillLibraryChanged event) {
    environments.refreshSkillPackage(event.ownerUserId(), event.packageId());
  }

  @TransactionalEventListener
  public void committed(SkillPackagesChanged event) {
    online(EnvironmentId.of(event.environmentId()));
  }

  /** Best-effort hint only; reconnects and new turns reconcile the complete plan again. */
  public void online(EnvironmentId environment) {
    try {
      executor.execute(
          () -> {
            try {
              routes.ready(environment).ifPresent(relay::sync);
            } catch (RuntimeException failure) {
              log.warn(
                  "Skill refresh failed for environment {}: {}",
                  environment.value(),
                  failure.getClass().getSimpleName());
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
