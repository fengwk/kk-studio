package fun.fengwk.kkstudio.platform.harness.prompt;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.simple.JdbcClient;

import fun.fengwk.kkstudio.platform.account.StudioUserLock;
import fun.fengwk.kkstudio.platform.orchestration.ChatSpaceRelations;
import fun.fengwk.kkstudio.platform.orchestration.PluginPromptTaskOriginAccess;
import fun.fengwk.kkstudio.platform.plugin.prompt.PluginPromptTaskOrigin;

import java.util.UUID;

class PluginPromptTaskOriginResolverTest {

  @Test
  void canvasOperationsFailExplicitlyWhenCanvasAdapterIsAbsent() {
    ObjectProvider<PluginPromptTaskOriginAccess> canvasOrigins = mock(ObjectProvider.class);
    PluginPromptTaskOriginResolver resolver =
        new PluginPromptTaskOriginResolver(
            mock(JdbcClient.class),
            mock(StudioUserLock.class),
            mock(ChatSpaceRelations.class),
            canvasOrigins);
    PluginPromptTaskOrigin origin =
        new PluginPromptTaskOrigin(UUID.randomUUID(), UUID.randomUUID());

    assertEquals(
        "Canvas plugin prompt origin access is unavailable",
        assertThrows(IllegalStateException.class, () -> resolver.actor(origin)).getMessage());
    assertThrows(IllegalStateException.class, () -> resolver.activeBinding(origin));
    assertThrows(IllegalStateException.class, () -> resolver.lockActiveBinding(origin));
    assertThrows(IllegalStateException.class, () -> resolver.lockAcceptedActor(origin));
  }
}
