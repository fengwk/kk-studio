package fun.fengwk.kkstudio.platform.plugin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.platform.plugin.prompt.PluginPromptContent;
import fun.fengwk.kkstudio.platform.plugin.prompt.PluginPromptResources;
import fun.fengwk.kkstudio.platform.plugin.prompt.PluginPromptTaskOrigin;
import fun.fengwk.kkstudio.platform.plugin.prompt.PluginPromptTasks;

import java.io.InputStream;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.function.BooleanSupplier;

class PluginContextTest {

  @Test
  void keepsAllFourHostPorts() {
    PluginCredentialAccess access = new NoopCredentialAccess();
    PluginPromptTasks tasks = new NoopPromptTasks();
    PluginPromptResources resources = new NoopPromptResources();

    PluginResourceGateway gateway = mock(PluginResourceGateway.class);
    PluginContext bound = new PluginContext(access, gateway, tasks, resources);
    assertSame(access, bound.credentialAccess());
    assertSame(gateway, bound.resourceGateway());
    assertSame(tasks, bound.promptTasks());
    assertSame(resources, bound.promptResources());
  }

  @Test
  void rejectsNullFields() {
    PluginCredentialAccess access = new NoopCredentialAccess();

    assertThrows(
        NullPointerException.class,
        () ->
            new PluginContext(
                null,
                mock(PluginResourceGateway.class),
                new NoopPromptTasks(),
                new NoopPromptResources()));
    assertThrows(
        NullPointerException.class,
        () -> new PluginContext(access, null, new NoopPromptTasks(), new NoopPromptResources()));
    assertThrows(
        NullPointerException.class,
        () ->
            new PluginContext(
                access, mock(PluginResourceGateway.class), null, new NoopPromptResources()));
    assertThrows(
        NullPointerException.class,
        () ->
            new PluginContext(
                access, mock(PluginResourceGateway.class), new NoopPromptTasks(), null));
  }

  private static final class NoopCredentialAccess implements PluginCredentialAccess {

    @Override
    public PluginCredentialSnapshot resolve() {
      throw new UnsupportedOperationException();
    }

    @Override
    public boolean rejectUsed(PluginCredentialSnapshot snapshot, String error) {
      return false;
    }
  }

  private static final class NoopPromptTasks implements PluginPromptTasks {

    @Override
    public UUID submit(
        PluginPromptTaskOrigin origin,
        UUID agentId,
        String systemText,
        List<PluginPromptContent> contents) {
      throw new UnsupportedOperationException();
    }

    @Override
    public String await(
        PluginPromptTaskOrigin origin,
        UUID taskId,
        Duration timeout,
        BooleanSupplier continueWaiting) {
      throw new UnsupportedOperationException();
    }

    @Override
    public void stop(PluginPromptTaskOrigin origin) {
      throw new UnsupportedOperationException();
    }
  }

  private static final class NoopPromptResources implements PluginPromptResources {

    @Override
    public StagedResource stage(
        String filename, String mediaType, InputStream input, long expectedSize) {
      throw new UnsupportedOperationException();
    }

    @Override
    public void discard(StagedResource resource) {
      throw new UnsupportedOperationException();
    }
  }

  /** 断言记录组件形态：四端口顺序固定为 credentialAccess / resourceGateway / promptTasks / promptResources。 */
  @Test
  void recordComponentsKeepStableOrder() {
    var components = PluginContext.class.getRecordComponents();

    assertEquals(4, components.length);
    assertEquals("credentialAccess", components[0].getName());
    assertEquals("resourceGateway", components[1].getName());
    assertEquals("promptTasks", components[2].getName());
    assertEquals("promptResources", components[3].getName());
  }
}
