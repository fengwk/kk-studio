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

class ScheduleDispatcherConfigurationTest {

  @Test
  void registersScheduleLifecycleWhenHarnessRuntimeWorkersEnabled() {
    try (AnnotationConfigApplicationContext context =
        createContext(Map.of("kk-studio.harness.runtime.workers-enabled", "true"))) {
      assertTrue(context.containsBean("scheduleLifecycle"));
      WorkDispatcherLifecycle lifecycle =
          context.getBean("scheduleLifecycle", WorkDispatcherLifecycle.class);
      assertTrue(lifecycle.isRunning());
    }
  }

  @Test
  void skipsScheduleLifecycleWhenWorkersDisabledOrUnset() {
    try (AnnotationConfigApplicationContext disabled =
        createContext(Map.of("kk-studio.harness.runtime.workers-enabled", "false"))) {
      assertFalse(disabled.containsBean("scheduleLifecycle"));
    }
    try (AnnotationConfigApplicationContext unset = createContext(Map.of())) {
      assertFalse(unset.containsBean("scheduleLifecycle"));
    }
  }

  private static AnnotationConfigApplicationContext createContext(Map<String, Object> properties) {
    AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext();
    if (!properties.isEmpty()) {
      context
          .getEnvironment()
          .getPropertySources()
          .addFirst(new MapPropertySource("test", properties));
    }
    context.registerBean(
        ScheduleDispatcher.class,
        () -> {
          ScheduleDispatcher schedules = mock(ScheduleDispatcher.class);
          when(schedules.claim()).thenReturn(Optional.empty());
          return schedules;
        });
    context.registerBean(NotificationBus.class, () -> mock(NotificationBus.class));
    context.register(ScheduleDispatcherConfiguration.class);
    context.refresh();
    context.start();
    return context;
  }
}
