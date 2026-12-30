package fun.fengwk.kkstudio.studio;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;

import fun.fengwk.kkstudio.common.notification.NotificationBus;
import fun.fengwk.kkstudio.work.WorkDispatcherLifecycle;

import java.util.Map;
import java.util.Optional;

class SpaceRebuildDispatcherConfigurationTest {
  @Test
  void registersIndependentRebuildLifecycleOnlyWhenWorkersEnabled() {
    try (AnnotationConfigApplicationContext context = createContext(true)) {
      assertTrue(context.containsBean("spaceRebuildLifecycle"));
      assertTrue(
          context.getBean("spaceRebuildLifecycle", WorkDispatcherLifecycle.class).isRunning());
    }
    try (AnnotationConfigApplicationContext context = createContext(false)) {
      assertFalse(context.containsBean("spaceRebuildLifecycle"));
    }
  }

  private static AnnotationConfigApplicationContext createContext(boolean enabled) {
    AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext();
    context
        .getEnvironment()
        .getPropertySources()
        .addFirst(
            new MapPropertySource(
                "test",
                Map.of("kk-studio.harness.runtime.workers-enabled", Boolean.toString(enabled))));
    context.registerBean(
        SpaceRebuildRecovery.class,
        () -> {
          SpaceRebuildRecovery recovery = mock(SpaceRebuildRecovery.class);
          when(recovery.claim()).thenReturn(Optional.empty());
          return recovery;
        });
    context.registerBean(NotificationBus.class, () -> mock(NotificationBus.class));
    context.register(SpaceRebuildDispatcherConfiguration.class);
    context.refresh();
    context.start();
    return context;
  }
}
