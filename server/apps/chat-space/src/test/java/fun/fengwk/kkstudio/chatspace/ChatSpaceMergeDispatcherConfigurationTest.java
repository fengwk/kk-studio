package fun.fengwk.kkstudio.chatspace;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;

import fun.fengwk.kkstudio.common.notification.NotificationBus;

import java.util.Map;
import java.util.Optional;

class ChatSpaceMergeDispatcherConfigurationTest {
  @Test
  void registersLifecycleOnlyWhenHarnessWorkersEnabled() {
    try (var context = context(Map.of("kk-studio.harness.runtime.workers-enabled", "true"))) {
      assertTrue(context.containsBean("chatSpaceMergeLifecycle"));
    }
    try (var context = context(Map.of("kk-studio.harness.runtime.workers-enabled", "false"))) {
      assertFalse(context.containsBean("chatSpaceMergeLifecycle"));
    }
  }

  private static AnnotationConfigApplicationContext context(Map<String, Object> properties) {
    var context = new AnnotationConfigApplicationContext();
    context
        .getEnvironment()
        .getPropertySources()
        .addFirst(new MapPropertySource("test", properties));
    context.registerBean(
        ChatSpaceMerges.class,
        () -> {
          ChatSpaceMerges merges = mock(ChatSpaceMerges.class);
          when(merges.claim()).thenReturn(Optional.empty());
          return merges;
        });
    context.registerBean(NotificationBus.class, () -> mock(NotificationBus.class));
    context.register(ChatSpaceMergeDispatcherConfiguration.class);
    context.refresh();
    context.start();
    return context;
  }
}
