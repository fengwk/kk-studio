package fun.fengwk.kkstudio.chatspace;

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

class ChatSpaceRebuildDispatcherConfigurationTest {
  @Test
  void registersIndependentRebuildLifecycleOnlyWhenWorkersEnabled() {
    try (AnnotationConfigApplicationContext context = createContext(true)) {
      assertTrue(context.containsBean("chatSpaceRebuildLifecycle"));
      assertTrue(
          context.getBean("chatSpaceRebuildLifecycle", WorkDispatcherLifecycle.class).isRunning());
    }
    try (AnnotationConfigApplicationContext context = createContext(false)) {
      assertFalse(context.containsBean("chatSpaceRebuildLifecycle"));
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
        ChatSpaceRebuildRecovery.class,
        () -> {
          ChatSpaceRebuildRecovery recovery = mock(ChatSpaceRebuildRecovery.class);
          when(recovery.claim()).thenReturn(Optional.empty());
          return recovery;
        });
    context.registerBean(NotificationBus.class, () -> mock(NotificationBus.class));
    context.register(ChatSpaceRebuildDispatcherConfiguration.class);
    context.refresh();
    context.start();
    return context;
  }
}
