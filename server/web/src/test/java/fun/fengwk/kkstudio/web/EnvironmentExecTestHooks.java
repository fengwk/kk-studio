package fun.fengwk.kkstudio.web;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.withSettings;

import org.mockito.invocation.InvocationOnMock;
import org.mockito.stubbing.Answer;
import org.springframework.beans.factory.config.BeanPostProcessor;

import fun.fengwk.kkstudio.platform.daemon.relay.RelayConnections;
import fun.fengwk.kkstudio.platform.daemon.server.DaemonRegistration;
import fun.fengwk.kkstudio.platform.daemon.server.EnvironmentDaemonServer;
import fun.fengwk.kkstudio.platform.harness.access.ExecutionLookup;
import fun.fengwk.kkstudio.platform.harness.access.HarnessExecutionLookup;
import fun.fengwk.kkstudio.platform.orchestration.relay.SkillRelay;

import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;

/** Installs test interceptors before the daemon and notification threads can use the beans. */
final class EnvironmentExecTestHooks implements BeanPostProcessor {
  final AtomicReference<BiConsumer<DaemonRegistration, Runnable>> onAdmission =
      new AtomicReference<>();
  final AtomicReference<Answer<?>> queryReceipts = new AtomicReference<>();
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
    if (bean instanceof RelayConnections real) {
      return mock(
          RelayConnections.class,
          withSettings()
              .spiedInstance(real)
              .defaultAnswer(
                  call ->
                      call.getMethod().getName().equals("openRelay") && !fromSkillRelay()
                          ? callHook(call, openRelay.get())
                          : call.callRealMethod()));
    }
    if (bean instanceof ExecutionLookup real) {
      // Observe the result after the production lookup's transaction interceptor has returned.
      return mock(
          HarnessExecutionLookup.class,
          withSettings()
              .defaultAnswer(
                  call -> {
                    if (!call.getMethod().getName().equals("find")) {
                      return call.getMethod().invoke(real, call.getArguments());
                    }
                    var result = real.find(call.getArgument(0));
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
                  }));
    }
    return bean;
  }

  EnvironmentDaemonServer daemonServer() {
    return daemonServer;
  }

  void disarm() {
    onAdmission.set(null);
    queryReceipts.set(null);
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

  private static boolean fromSkillRelay() {
    return StackWalker.getInstance()
        .walk(
            frames ->
                frames.anyMatch(frame -> frame.getClassName().equals(SkillRelay.class.getName())));
  }

  private static Object callHook(InvocationOnMock call, Answer<?> hook) throws Throwable {
    return hook == null ? call.callRealMethod() : hook.answer(call);
  }

  @FunctionalInterface
  interface LookupObserver {
    void accept(Optional<ExecutionLookup.Execution> execution) throws InterruptedException;
  }
}
