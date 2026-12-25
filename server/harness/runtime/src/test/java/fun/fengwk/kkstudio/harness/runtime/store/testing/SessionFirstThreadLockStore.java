package fun.fengwk.kkstudio.harness.runtime.store.testing;

import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.util.HashSet;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;

/**
 * 测试代理：每个事务内锁定既有 Thread 前，必须已锁定其所属 Session。
 *
 * <p>用于确定性守卫会追加 Session FK 子行的运行路径，避免测试依赖 PostgreSQL 真实死锁的竞态时序。经守卫锁定的 Thread 记入调用方传入的集合，
 * 用例据此确认守卫确实覆盖了被测路径。
 */
public final class SessionFirstThreadLockStore {

  private SessionFirstThreadLockStore() {}

  public static HarnessStore wrap(HarnessStore delegate, Set<UUID> lockedThreads) {
    return (HarnessStore)
        Proxy.newProxyInstance(
            HarnessStore.class.getClassLoader(),
            new Class<?>[] {HarnessStore.class},
            (proxy, method, arguments) -> {
              if (method.getName().equals("transaction")) {
                @SuppressWarnings("unchecked")
                Function<HarnessStore.Transaction, ?> callback =
                    (Function<HarnessStore.Transaction, ?>) arguments[0];
                return delegate.transaction(tx -> callback.apply(guard(tx, lockedThreads)));
              }
              try {
                return method.invoke(delegate, arguments);
              } catch (InvocationTargetException error) {
                throw error.getCause();
              }
            });
  }

  private static HarnessStore.Transaction guard(
      HarnessStore.Transaction tx, Set<UUID> lockedThreads) {
    Set<UUID> lockedSessions = new HashSet<>();
    return StoreCallProbe.wrap(
        tx,
        (call, next) -> {
          if (call.operation().equals("threads.lock")) {
            UUID threadId = (UUID) call.argument(0);
            ThreadState thread = tx.threads().find(threadId).orElse(null);
            if (thread != null && !lockedSessions.contains(thread.sessionId())) {
              throw new AssertionError(
                  "thread " + threadId + " was locked before session " + thread.sessionId());
            }
            lockedThreads.add(threadId);
          }
          Object result = next.invoke();
          if (call.operation().startsWith("sessions.lockFor")
              && result instanceof Optional<?> session
              && session.isPresent()) {
            lockedSessions.add((UUID) call.argument(0));
          }
          return result;
        });
  }
}
