package fun.fengwk.kkstudio.harness.spi.store;

import fun.fengwk.kkstudio.harness.spi.work.ClaimedWork;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BooleanSupplier;

/**
 * per-invocation atomic admission guard 与本地 execution registry。
 *
 * <p>以稳定 stripe 的 {@link ReentrantLock} 提供 per-invocation 线性化准入：
 *
 * <ul>
 *   <li>类级泛型：registry 路径与 execution 强类型绑定，内部无 unchecked 转换。
 *   <li>同 token 去重：同一 claim 的重复 / 并发投递直接拒绝准入，不 cancel、不 mutation。
 *   <li>内部复核 DB claim ownership：准入前在 stripe 锁内复核 DB 所有权，确认当前 claim 为有效 owner。
 *   <li>失权无取消副作用：DB 复核失权时绝不取消或干扰正在运行的合法 execution。
 *   <li>代际替换：新 claim 证实持有 DB 所有权后，原子捕获旧 execution，并在锁外 abandon，使旧 claim 安全退场。
 *   <li>close 后新准入不创建 slot、不执行 verifier。已通过末次检查的在途准入可能随后发布空 slot，由 ticket 关闭时释放；关闭后不可 attach。
 * </ul>
 */
public final class ClaimAdmissionGuard<E extends ClaimAdmissionGuard.GuardedExecution> {

  private static final int LOCK_STRIPES = 64;

  /** 进程内 execution 的最小契约：绑定 claim，并可被本地放弃。 */
  public interface GuardedExecution {
    ClaimedWork claim();

    void abandon();
  }

  private static final class Entry<E extends GuardedExecution> {
    private final UUID token;
    private volatile E execution;
    private volatile boolean superseded;

    private Entry(UUID token) {
      this.token = token;
    }
  }

  /** 一次准入的票据：登记 execution、查询是否被替代，关闭时释放未 attach 的 slot。 */
  public static final class Ticket<E extends GuardedExecution> implements AutoCloseable {
    private final ClaimAdmissionGuard<E> guard;
    private final Long invocationId;

    /** {@code null} 表示 guard 已 close：迟到准入不持有 slot，只能按既有路由收敛。 */
    private final Entry<E> entry;

    private final AtomicBoolean closed = new AtomicBoolean();

    private Ticket(ClaimAdmissionGuard<E> guard, Long invocationId, Entry<E> entry) {
      this.guard = guard;
      this.invocationId = invocationId;
      this.entry = entry;
    }

    public boolean isSuperseded() {
      return entry == null || entry.superseded;
    }

    public boolean attach(E execution) {
      return entry != null && guard.attach(this, entry, execution);
    }

    @Override
    public void close() {
      if (!closed.compareAndSet(false, true) || entry == null) {
        return;
      }
      guard.releaseTicket(invocationId, entry);
    }
  }

  private final ConcurrentHashMap<Long, Entry<E>> entries = new ConcurrentHashMap<>();
  private final ReentrantLock[] locks = new ReentrantLock[LOCK_STRIPES];
  private volatile boolean closed;

  ClaimAdmissionGuard() {
    for (int i = 0; i < locks.length; i++) {
      locks[i] = new ReentrantLock();
    }
  }

  Ticket<E> tryAdmit(ClaimedWork claim, BooleanSupplier claimVerifier) {
    Objects.requireNonNull(claim, "claim");
    Objects.requireNonNull(claimVerifier, "claimVerifier");
    Long invocationId = claim.target().id();
    if (closed) {
      // close 后迟到准入：不创建 slot、不执行 verifier，返回不可 attach 的 ticket，由调用方按既有路由收敛。
      return new Ticket<>(this, invocationId, null);
    }
    UUID token = claim.leaseToken();
    E toAbandon = null;
    Ticket<E> admitted;
    ReentrantLock lock = lockFor(invocationId);
    lock.lock();
    try {
      if (closed) {
        return new Ticket<>(this, invocationId, null);
      }
      Entry<E> current = entries.get(invocationId);
      if (current != null && token.equals(current.token)) {
        return closed ? new Ticket<>(this, invocationId, null) : null;
      }
      boolean verified = claimVerifier.getAsBoolean();
      if (closed) {
        return new Ticket<>(this, invocationId, null);
      }
      if (!verified) {
        return null;
      }
      if (current != null) {
        current.superseded = true;
        if (current.execution != null) {
          toAbandon = current.execution;
        }
      }
      Entry<E> next = new Entry<>(token);
      entries.put(invocationId, next);
      admitted = new Ticket<>(this, invocationId, next);
    } finally {
      lock.unlock();
    }
    if (toAbandon != null) {
      toAbandon.abandon();
    }
    return admitted;
  }

  private boolean attach(Ticket<E> ticket, Entry<E> entry, E execution) {
    Objects.requireNonNull(execution, "execution");
    if (closed) {
      return false;
    }
    ReentrantLock lock = lockFor(ticket.invocationId);
    lock.lock();
    try {
      if (closed) {
        return false;
      }
      Entry<E> current = entries.get(ticket.invocationId);
      if (current == entry && !current.superseded) {
        current.execution = execution;
        return true;
      }
      return false;
    } finally {
      lock.unlock();
    }
  }

  private void releaseTicket(Long invocationId, Entry<E> entry) {
    ReentrantLock lock = lockFor(invocationId);
    lock.lock();
    try {
      Entry<E> current = entries.get(invocationId);
      if (current == entry && current.execution == null && !current.superseded) {
        entries.remove(invocationId, entry);
      }
    } finally {
      lock.unlock();
    }
  }

  E getExecution(Long invocationId) {
    Objects.requireNonNull(invocationId, "invocationId");
    Entry<E> entry = entries.get(invocationId);
    if (entry != null && !entry.superseded) {
      return entry.execution;
    }
    return null;
  }

  boolean cancel(Long invocationId) {
    Objects.requireNonNull(invocationId, "invocationId");
    E execution;
    ReentrantLock lock = lockFor(invocationId);
    lock.lock();
    try {
      Entry<E> current = entries.get(invocationId);
      if (current == null) {
        return false;
      }
      current.superseded = true;
      execution = current.execution;
      entries.remove(invocationId, current);
    } finally {
      lock.unlock();
    }
    if (execution != null) {
      execution.abandon();
    }
    return true;
  }

  void releaseExecution(E execution) {
    if (execution == null) {
      return;
    }
    Long invocationId = execution.claim().target().id();
    ReentrantLock lock = lockFor(invocationId);
    lock.lock();
    try {
      Entry<E> current = entries.get(invocationId);
      if (current != null && current.execution == execution) {
        entries.remove(invocationId, current);
      }
    } finally {
      lock.unlock();
    }
  }

  boolean hasActiveExecution() {
    for (Entry<E> entry : entries.values()) {
      if (entry.execution != null && !entry.superseded) {
        return true;
      }
    }
    return false;
  }

  List<E> activeExecutions() {
    List<E> active = new ArrayList<>();
    for (Entry<E> entry : entries.values()) {
      E execution = entry.execution;
      if (execution != null && !entry.superseded) {
        active.add(execution);
      }
    }
    return active;
  }

  boolean isClosed() {
    return closed;
  }

  /** 停止准入并放弃全部已登记的 execution，返回这些 execution；重复关闭返回空表。 */
  List<E> close() {
    closed = true;
    List<E> toAbandon = new ArrayList<>();
    for (Long id : List.copyOf(entries.keySet())) {
      ReentrantLock lock = lockFor(id);
      lock.lock();
      try {
        Entry<E> current = entries.remove(id);
        if (current != null) {
          current.superseded = true;
          if (current.execution != null) {
            toAbandon.add(current.execution);
          }
        }
      } finally {
        lock.unlock();
      }
    }
    for (E execution : toAbandon) {
      execution.abandon();
    }
    return toAbandon;
  }

  private ReentrantLock lockFor(Long invocationId) {
    return locks[Math.floorMod(invocationId.hashCode(), locks.length)];
  }
}
