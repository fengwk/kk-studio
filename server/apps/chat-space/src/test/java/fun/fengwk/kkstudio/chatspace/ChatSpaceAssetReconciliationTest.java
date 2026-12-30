package fun.fengwk.kkstudio.chatspace;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;
import org.springframework.jdbc.core.simple.JdbcClient;

import fun.fengwk.kkstudio.platform.orchestration.SpaceDirectoryInputs;

import java.util.Map;
import java.util.concurrent.ScheduledExecutorService;

class ChatSpaceAssetReconciliationTest {
  private static final String WORKERS = "kk-studio.harness.runtime.workers-enabled";

  @Test
  void skipsReconciliationWhenWorkersDisabledOrUnset() {
    try (var disabled = context(Map.of(WORKERS, "false"));
        var unset = context(Map.of())) {
      assertTrue(disabled.getBeansOfType(ChatSpaceAssetReconciliation.class).isEmpty());
      assertTrue(unset.getBeansOfType(ChatSpaceAssetReconciliation.class).isEmpty());
      assertTrue(disabled.getBeansOfType(ScheduledExecutorService.class).isEmpty());
      assertTrue(unset.getBeansOfType(ScheduledExecutorService.class).isEmpty());
    }
  }

  @Test
  void enabledContextStartsStopsAndClosesTimer() {
    ScheduledExecutorService timer;
    try (var enabled = context(Map.of(WORKERS, "true"))) {
      var worker = enabled.getBean(ChatSpaceAssetReconciliation.class);
      timer = enabled.getBean(ScheduledExecutorService.class);
      assertTrue(worker.isRunning());
      enabled.stop();
      assertFalse(worker.isRunning());
      enabled.start();
      assertTrue(worker.isRunning());
    }
    assertTrue(timer.isShutdown());
  }

  private AnnotationConfigApplicationContext context(Map<String, Object> properties) {
    var context = new AnnotationConfigApplicationContext();
    context
        .getEnvironment()
        .getPropertySources()
        .addFirst(new MapPropertySource("test", properties));
    context.registerBean(JdbcClient.class, () -> mock(JdbcClient.class));
    context.registerBean(SpaceDirectoryInputs.class, () -> mock(SpaceDirectoryInputs.class));
    context.registerBean(ChatSpaceRevocations.class, () -> mock(ChatSpaceRevocations.class));
    context.register(ChatSpaceAssetReconciliation.class);
    context.refresh();
    return context;
  }
}
