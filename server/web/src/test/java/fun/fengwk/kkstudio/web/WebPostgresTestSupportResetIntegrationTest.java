package fun.fengwk.kkstudio.web;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.InOrder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.SmartLifecycle;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import fun.fengwk.kkstudio.harness.api.thread.ThreadRuntimeStatus;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.api.thread.ThreadStatus;
import fun.fengwk.kkstudio.platform.events.PostCommitDispatcher;
import fun.fengwk.kkstudio.platform.notification.PostgresNotificationBus;
import fun.fengwk.kkstudio.platform.orchestration.StorageMaintenance;
import fun.fengwk.kkstudio.platform.pluginhost.credential.PluginCredentialRefreshDispatcher;

import java.util.List;

/**
 * 共享 Schema 重建与后台数据库生命周期协调的契约测试。
 *
 * <p>通知总线的调用由委托包装器记录，监听线程仍由原始总线实例管理，确保真实 resync barrier 可以完成。凭据刷新和存储维护使用 {@link MockitoSpyBean}。
 * 测试确认自动 {@code @BeforeEach} 后全部处于运行状态，再手动执行基座的 reset：验证所有 stop 排在 start 前、只有重置前运行的 bean
 * 恢复运行，以及重建后的 Schema 包含 fixture seed。另固定「类结束关闭 Context」的基座约定。
 */
@Import(WebPostgresTestSupportResetIntegrationTest.BusRecordingConfiguration.class)
class WebPostgresTestSupportResetIntegrationTest extends WebPostgresTestSupport {

  @Autowired private PostgresNotificationBus notificationBus;

  @Autowired private BusCallRecorder busCallRecorder;

  @MockitoSpyBean private PluginCredentialRefreshDispatcher pluginCredentialRefreshDispatcher;

  @MockitoSpyBean private StorageMaintenance storageMaintenance;

  @Autowired private JdbcClient jdbcClient;
  @MockitoSpyBean private PostCommitDispatcher dispatcher;

  @Test
  void idleTreeRequiresRootAndIdleChildren() {
    ThreadState root = mock(ThreadState.class);
    ThreadState child = mock(ThreadState.class);
    when(root.id()).thenReturn(1L);
    when(child.id()).thenReturn(2L);
    var idleRoot = new ThreadStatus(root, ThreadRuntimeStatus.IDLE, null);
    var idleChild = new ThreadStatus(child, ThreadRuntimeStatus.IDLE, null);
    assertFalse(executionTreeIdle(1L, List.of()));
    assertFalse(executionTreeIdle(1L, List.of(idleChild)));
    assertFalse(
        executionTreeIdle(
            1L, List.of(idleRoot, new ThreadStatus(child, ThreadRuntimeStatus.RUNNING, null))));
    assertTrue(executionTreeIdle(1L, List.of(idleRoot, idleChild)));
  }

  @BeforeEach
  void allDatabaseLifecyclesRunAfterAutomaticReset() {
    assertSame(busCallRecorder.wrapper, notificationBus, "must observe the wrapped bus bean");
    for (SmartLifecycle lifecycle : databaseLifecycles()) {
      assertTrue(
          lifecycle.isRunning(),
          () -> lifecycle.getClass().getName() + " must be running before the manual reset");
    }
  }

  @Test
  void manualResetStopsAllDatabaseLifecyclesBeforeRestartingThem() throws Exception {
    List<SmartLifecycle> lifecycles = databaseLifecycles();
    clearInvocations(lifecycles.toArray());

    resetAndApplySchema();

    InOrder inOrder = inOrder(lifecycles.toArray());
    for (SmartLifecycle lifecycle : lifecycles) {
      inOrder.verify(lifecycle).stop();
    }
    for (SmartLifecycle lifecycle : lifecycles) {
      inOrder.verify(lifecycle).start();
    }
    for (SmartLifecycle lifecycle : lifecycles) {
      verify(lifecycle).stop();
      verify(lifecycle).start();
      assertTrue(
          lifecycle.isRunning(),
          () -> lifecycle.getClass().getName() + " must run again after the reset");
    }
    // reset 会重建 schema 并重新执行 baseline/seed，fixture 默认助手必须仍在。
    assertEquals(
        1L,
        jdbcClient
            .sql("select count(*) from agent where name = 'default-assistant'")
            .query(Long.class)
            .single());
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void manualResetDoesNotStartALifecycleThatWasAlreadyStopped(boolean stopDispatcher)
      throws Exception {
    // 只暂停一个 bean：reset 不得启动它；仅在 Schema 已恢复时清理现场，不重启半迁移库。
    SmartLifecycle stopped = stopDispatcher ? dispatcher : pluginCredentialRefreshDispatcher;
    stopped.stop();
    assertFalse(stopped.isRunning());
    clearInvocations(databaseLifecycles().toArray());

    boolean resetCompleted = false;
    try {
      resetAndApplySchema();
      resetCompleted = true;

      verify(stopped, never()).stop();
      verify(stopped, never()).start();
      assertFalse(stopped.isRunning());

      InOrder inOrder = inOrder(databaseLifecycles().toArray());
      for (SmartLifecycle lifecycle : runningExcept(stopped)) {
        inOrder.verify(lifecycle).stop();
      }
      for (SmartLifecycle lifecycle : runningExcept(stopped)) {
        inOrder.verify(lifecycle).start();
      }
      for (SmartLifecycle lifecycle : runningExcept(stopped)) {
        verify(lifecycle).stop();
        verify(lifecycle).start();
        assertTrue(lifecycle.isRunning());
      }
      assertEquals(
          1L,
          jdbcClient
              .sql("select count(*) from agent where name = 'default-assistant'")
              .query(Long.class)
              .single());
    } finally {
      if (resetCompleted && !stopped.isRunning()) {
        stopped.start();
      }
    }
  }

  @Test
  void supportDirtiesItsContextAfterEachClass() {
    // 每个测试类结束后关闭自己的 Context，避免其它缓存 Context 的后台事务继续访问共享 schema。
    DirtiesContext dirtiesContext =
        WebPostgresTestSupport.class.getAnnotation(DirtiesContext.class);
    assertNotNull(dirtiesContext, "WebPostgresTestSupport must declare @DirtiesContext");
    assertEquals(DirtiesContext.ClassMode.AFTER_CLASS, dirtiesContext.classMode());
  }

  private List<SmartLifecycle> databaseLifecycles() {
    return List.of(
        dispatcher, notificationBus, pluginCredentialRefreshDispatcher, storageMaintenance);
  }

  private List<SmartLifecycle> runningExcept(SmartLifecycle stopped) {
    return databaseLifecycles().stream().filter(lifecycle -> lifecycle != stopped).toList();
  }

  @TestConfiguration(proxyBeanMethods = false)
  static class BusRecordingConfiguration {
    @Bean
    static BusCallRecorder busCallRecorder() {
      return new BusCallRecorder();
    }
  }

  static final class BusCallRecorder implements BeanPostProcessor {
    private PostgresNotificationBus wrapper;

    @Override
    public Object postProcessAfterInitialization(Object bean, String beanName) {
      if (bean instanceof PostgresNotificationBus real) {
        // A spy copies the bus fields, but the listeners still belong to the original instance.
        wrapper =
            mock(PostgresNotificationBus.class, withSettings().defaultAnswer(delegatesTo(real)));
        return wrapper;
      }
      return bean;
    }
  }
}
