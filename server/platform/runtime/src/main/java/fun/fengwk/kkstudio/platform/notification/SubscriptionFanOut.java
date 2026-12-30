package fun.fengwk.kkstudio.platform.notification;

import lombok.extern.slf4j.Slf4j;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * 平台内共享的组合式订阅容器：只共享 Long 定点/全局注册、注销与消费者隔离 fan-out，不携带任何领域事件语义。
 *
 * <p>边界模块（Harness、Environment 等）的进程内 Hub 直接组合本类，避免各自复制注册与投递实现。注册（{@code compute} 内 add
 * 与集合创建原子完成）与最后注销（{@code computeIfPresent} 内 remove-if-empty 原子完成）在同一 key 上串行化，杜绝「新订阅者加入已移除集合」的
 * detached subscriber；注销动作幂等。{@code key} 为 null 表示全局订阅（接收全部投递）。
 *
 * <p>{@link #publish} 只投递对应 key 与全局订阅者，{@link #broadcast} 投递全部订阅者且全局只投递一次。单个消费者抛出的 {@link
 * RuntimeException} 只隔离该消费者，不阻断其余消费者与后续通知；{@link Error} 不被吞掉。
 *
 * <p>Harness 失效通知源与 web 的环境失效 hub 共用本容器，因此它只承载订阅语义，不引入任一业务领域的事实。
 */
@Slf4j
public final class SubscriptionFanOut<E> {

  private final Map<Long, Subscribers<E>> keyedSubscribers = new ConcurrentHashMap<>();
  private final Subscribers<E> globalSubscribers = new Subscribers<>();

  /** 注册订阅并返回幂等的注销动作；关闭只移除后续投递的订阅，不撤回已取得的 fan-out 快照。 */
  public Runnable subscribe(Long key, Consumer<E> consumer) {
    Objects.requireNonNull(consumer, "consumer");
    if (key == null) {
      globalSubscribers.add(consumer);
      return once(() -> globalSubscribers.removeAndIsEmpty(consumer));
    }
    keyedSubscribers.compute(
        key,
        (id, existing) -> {
          Subscribers<E> subscribers = existing != null ? existing : new Subscribers<>();
          subscribers.add(consumer);
          return subscribers;
        });
    return once(() -> release(key, consumer));
  }

  /** 定点投递：对应 key 的订阅者与全部全局订阅者各收到一次。 */
  public void publish(Long key, E event) {
    for (Consumer<E> consumer : globalSubscribers.snapshot) {
      deliver(consumer, event);
    }
    Subscribers<E> subscribers = keyedSubscribers.get(key);
    if (subscribers != null) {
      for (Consumer<E> consumer : subscribers.snapshot) {
        deliver(consumer, event);
      }
    }
  }

  /** 全量投递：全部订阅者各收到一次，全局订阅者只收到一次。 */
  public void broadcast(E event) {
    for (Consumer<E> consumer : globalSubscribers.snapshot) {
      deliver(consumer, event);
    }
    for (Subscribers<E> subscribers : keyedSubscribers.values()) {
      for (Consumer<E> consumer : subscribers.snapshot) {
        deliver(consumer, event);
      }
    }
  }

  private void release(Long key, Consumer<E> consumer) {
    keyedSubscribers.computeIfPresent(
        key, (id, subscribers) -> subscribers.removeAndIsEmpty(consumer) ? null : subscribers);
  }

  /** 同一范围内相同消费者只投递一次；最后一个注册注销后才移出快照。 */
  private static final class Subscribers<E> {
    private final Map<Consumer<E>, Integer> counts = new LinkedHashMap<>();
    private volatile List<Consumer<E>> snapshot = List.of();

    synchronized void add(Consumer<E> consumer) {
      if (counts.merge(consumer, 1, Integer::sum) == 1) {
        snapshot = List.copyOf(counts.keySet());
      }
    }

    synchronized boolean removeAndIsEmpty(Consumer<E> consumer) {
      if (counts.computeIfPresent(consumer, (key, count) -> count == 1 ? null : count - 1)
          == null) {
        snapshot = List.copyOf(counts.keySet());
      }
      return counts.isEmpty();
    }
  }

  private static Runnable once(Runnable release) {
    AtomicBoolean released = new AtomicBoolean();
    return () -> {
      if (released.compareAndSet(false, true)) {
        release.run();
      }
    };
  }

  private static <E> void deliver(Consumer<E> consumer, E event) {
    try {
      consumer.accept(event);
    } catch (RuntimeException error) {
      // 只报告受控阶段与异常类型，不回显 callback 异常正文。
      log.warn("subscription fan-out delivery failed; errorType={}", error.getClass().getName());
    }
  }
}
