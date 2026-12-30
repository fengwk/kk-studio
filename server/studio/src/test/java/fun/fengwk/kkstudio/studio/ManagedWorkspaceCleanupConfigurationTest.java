package fun.fengwk.kkstudio.studio;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;

import fun.fengwk.kkstudio.common.notification.NotificationBus;
import fun.fengwk.kkstudio.work.WorkClaim;

import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

class ManagedWorkspaceCleanupConfigurationTest {
  @Test
  void onlyEnabledWorkerDrainsPendingCleanupOnStartup() throws InterruptedException {
    var cleanup = mock(ManagedWorkspaceCleanup.class);
    var claim = new WorkClaim(11L, 1L, UUID.randomUUID(), Instant.MAX, 9L);
    var dispatched = new CountDownLatch(1);
    when(cleanup.claim()).thenReturn(Optional.of(claim)).thenReturn(Optional.empty());
    doAnswer(
            i -> {
              dispatched.countDown();
              return null;
            })
        .when(cleanup)
        .dispatch(claim);
    try (var context = context(cleanup, false)) {
      assertFalse(context.containsBean("workspaceCleanupLifecycle"));
    }
    try (var context = context(cleanup, true)) {
      assertTrue(context.containsBean("workspaceCleanupLifecycle"));
      assertTrue(dispatched.await(5, TimeUnit.SECONDS));
    }
  }

  private AnnotationConfigApplicationContext context(
      ManagedWorkspaceCleanup cleanup, boolean enabled) {
    var context = new AnnotationConfigApplicationContext();
    context
        .getEnvironment()
        .getPropertySources()
        .addFirst(
            new MapPropertySource(
                "test",
                Map.of("kk-studio.harness.runtime.workers-enabled", Boolean.toString(enabled))));
    context.registerBean(ManagedWorkspaceCleanup.class, () -> cleanup);
    context.registerBean(NotificationBus.class, () -> mock(NotificationBus.class));
    context.register(ManagedWorkspaceCleanupConfiguration.class);
    context.refresh();
    context.start();
    return context;
  }
}
