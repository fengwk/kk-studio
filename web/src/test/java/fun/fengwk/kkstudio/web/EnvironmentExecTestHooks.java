package fun.fengwk.kkstudio.web;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.withSettings;

import org.mockito.invocation.InvocationOnMock;
import org.mockito.stubbing.Answer;
import org.springframework.beans.factory.config.BeanPostProcessor;

import fun.fengwk.kkstudio.platform.cluster.RelayGrants;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayConnections;
import fun.fengwk.kkstudio.platform.daemon.server.DaemonRegistration;
import fun.fengwk.kkstudio.platform.daemon.server.EnvironmentDaemonServer;
import fun.fengwk.kkstudio.platform.orchestration.ExecutionLookup;

import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;

/** Installs test interceptors before the daemon and notification threads can use the beans. */
final class EnvironmentExecTestHooks implements BeanPostProcessor {
  final AtomicReference<BiConsumer<DaemonRegistration, Runnable>> onAdmission =
      new AtomicReference<>();
  final AtomicReference<Answer<?>> queryReceipts = new AtomicReference<>();
  final AtomicReference<Answer<?>> issueExecGrant = new AtomicReference<>();
  final AtomicReference<Answer<?>> openRelay = new AtomicReference<>();
  final AtomicReference<LookupObserver> afterLookup = new AtomicReference<>();

  private EnvironmentDaemonServer daemonServer;

  @Override
  public Object postProcessAfterInitialization(Object bean, String beanName) {
    if (bean instanceof EnvironmentDaemonServer real) {
      daemonServer =
          mock(
              EnvironmentDaemonServer.class,
              withSettings().spiedInstance(real).defaultAnswer(this::dispatchDaemon));
      return daemonServer;
    }
    if (bean instanceof RelayGrants real) {
      return mock(
          RelayGrants.class,
          withSettings()
              .spiedInstance(real)
              .defaultAnswer(
                  call ->
                      call.getMethod().getName().equals("issueDaemon")
                              && call.getArguments().length == 3
                          ? callHook(call, issueExecGrant.get())
                          : call.callRealMethod()));
    }
    if (bean instanceof RelayConnections real) {
      return mock(
          RelayConnections.class,
          withSettings()
              .spiedInstance(real)
              .defaultAnswer(
                  call ->
                      call.getMethod().getName().equals("open")
                          ? callHook(call, openRelay.get())
                          : call.callRealMethod()));
    }
    if (bean instanceof ExecutionLookup real) {
      // Observe the result after the production lookup's transaction interceptor has returned.
      return (ExecutionLookup)
          executionId -> {
            var result = real.find(executionId);
            var observer = afterLookup.get();
            if (observer != null) {
              try {
                observer.accept(result);
              } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new AssertionError(interrupted);
              }
            }
            return result;
          };
    }
    return bean;
  }

  EnvironmentDaemonServer daemonServer() {
    return daemonServer;
  }

  void disarm() {
    onAdmission.set(null);
    queryReceipts.set(null);
    issueExecGrant.set(null);
    openRelay.set(null);
    afterLookup.set(null);
  }

  private Object dispatchDaemon(InvocationOnMock call) throws Throwable {
    switch (call.getMethod().getName()) {
      case "admit" -> {
        var observer = onAdmission.get();
        if (observer != null) {
          observer.accept(call.getArgument(0), call.getArgument(1));
        }
      }
      case "queryEnvOperationReceipts" -> {
        return callHook(call, queryReceipts.get());
      }
      default -> {}
    }
    return call.callRealMethod();
  }

  private static Object callHook(InvocationOnMock call, Answer<?> hook) throws Throwable {
    return hook == null ? call.callRealMethod() : hook.answer(call);
  }

  @FunctionalInterface
  interface LookupObserver {
    void accept(Optional<ExecutionLookup.Execution> execution) throws InterruptedException;
  }
}
