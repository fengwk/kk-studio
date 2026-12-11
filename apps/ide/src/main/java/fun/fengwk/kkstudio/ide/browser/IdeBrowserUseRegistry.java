package fun.fengwk.kkstudio.ide.browser;

import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.ide.browser.IdeOpenAdmission.Decision;
import fun.fengwk.kkstudio.ide.browser.IdeOpenAdmission.Request;
import fun.fengwk.kkstudio.ide.browser.IdeOpenAdmission.Result;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 事件节点本地 IDE 使用登记表。
 *
 * <p>只在真实物理连接建立后登记，断连即由该连接自己的 generation 删除；不写数据库、不做跨节点同步。每条连接第一次 accepted 的 browserSessionId
 * 固定下来，后续不同 browser session 一律拒绝。列表 revision 单调，同 revision 相同内容幂等，同 revision 不同内容与更低 revision 拒绝，更高
 * revision 原子替换。查找严格绑定 {@link ConnectionIdentity}，因此旧连接关闭不可能删除或查询新连接的状态。
 */
public final class IdeBrowserUseRegistry {

  /** 一次 ide-use 登记的裁决结果。 */
  public enum Acceptance {
    /** 首次登记或更高 revision 已原子替换。 */
    ACCEPTED,
    /** 同 revision 且内容完全相同，保持原状态。 */
    UNCHANGED,
    /** 该连接已经固定到另一个 browserSessionId。 */
    BROWSER_SESSION_MISMATCH,
    /** 同 revision 内容不同，或 revision 未前进。 */
    REVISION_CONFLICT,
    /** 连接已关闭或 generation 已过期。 */
    DISCONNECTED
  }

  public record IntentRevision(UUID viewId, UUID claimId, long intentRevision) {}

  public record Registration(Acceptance acceptance, List<IntentRevision> intents) {
    public Registration {
      intents = List.copyOf(intents);
    }
  }

  private static final class Pending {
    private final IdeBrowserUseView view;
    private final long revision;
    private UUID daemonInstanceId;

    private Pending(IdeBrowserUseView view, long revision) {
      this.view = view;
      this.revision = revision;
    }

    private IntentRevision ack() {
      return new IntentRevision(view.viewId(), view.claimId(), revision);
    }
  }

  private static final class Entry {
    private final long generation;
    private final UUID userId;
    private final UUID loginSessionId;
    private boolean active = true;
    private IdeBrowserUse usage;
    private Map<UUID, Pending> pending = Map.of();
    private final LinkedHashSet<EnvironmentId> mutatingEnvironments = new LinkedHashSet<>();

    private Entry(long generation, UUID userId, UUID loginSessionId) {
      this.generation = generation;
      this.userId = userId;
      this.loginSessionId = loginSessionId;
    }
  }

  private final ConcurrentHashMap<ConnectionIdentity, Entry> connections =
      new ConcurrentHashMap<>();
  private final AtomicLong generations = new AtomicLong();
  private final IdeConnectionEndedPublisher connectionEndedPublisher;

  public IdeBrowserUseRegistry(IdeConnectionEndedPublisher connectionEndedPublisher) {
    this.connectionEndedPublisher =
        Objects.requireNonNull(connectionEndedPublisher, "connectionEndedPublisher");
  }

  /**
   * 登记一条真实连接，返回只能删除本次登记的 generation。
   *
   * @throws IllegalStateException 同一 identity 已存在活动登记
   */
  public long register(ConnectionIdentity identity, UUID userId) {
    return register(identity, userId, null);
  }

  public long register(ConnectionIdentity identity, UUID userId, UUID loginSessionId) {
    Objects.requireNonNull(identity, "identity");
    Objects.requireNonNull(userId, "userId");
    long generation = generations.incrementAndGet();
    Entry entry = new Entry(generation, userId, loginSessionId);
    if (connections.putIfAbsent(identity, entry) != null) {
      throw new IllegalStateException("connection identity is already registered");
    }
    return generation;
  }

  /** 只删除与 {@code generation} 完全一致的登记；旧连接关闭不会影响新 generation。 */
  public List<EnvironmentId> unregister(ConnectionIdentity identity, long generation) {
    Objects.requireNonNull(identity, "identity");
    Entry entry = connections.get(identity);
    if (entry == null) {
      return List.of();
    }
    synchronized (entry) {
      if (entry.generation != generation || !entry.active) {
        return List.of();
      }
      entry.active = false;
      entry.usage = null;
      entry.pending = Map.of();
      connections.remove(identity, entry);
      List<EnvironmentId> environments = List.copyOf(entry.mutatingEnvironments);
      entry.mutatingEnvironments.clear();
      return environments;
    }
  }

  /**
   * Publishes the environments extracted by this generation's unregister, outside registry locks.
   */
  public void publishConnectionEnded(
      ConnectionIdentity identity, List<EnvironmentId> environments) {
    Objects.requireNonNull(identity, "identity");
    Objects.requireNonNull(environments, "environments");
    for (EnvironmentId environmentId : environments) {
      connectionEndedPublisher.publish(environmentId, identity);
    }
  }

  /**
   * 接受一条完整 ide-use 列表。
   *
   * @return 裁决结果；仅 {@link Acceptance#ACCEPTED} 与 {@link Acceptance#UNCHANGED} 应 ack
   */
  public Registration accept(ConnectionIdentity identity, long generation, IdeBrowserUse usage) {
    Objects.requireNonNull(identity, "identity");
    Objects.requireNonNull(usage, "usage");
    Entry entry = connections.get(identity);
    if (entry == null) {
      return new Registration(Acceptance.DISCONNECTED, List.of());
    }
    synchronized (entry) {
      if (!entry.active || entry.generation != generation) {
        return new Registration(Acceptance.DISCONNECTED, List.of());
      }
      IdeBrowserUse current = entry.usage;
      if (current != null) {
        if (!current.browserSessionId().equals(usage.browserSessionId())) {
          return new Registration(Acceptance.BROWSER_SESSION_MISMATCH, List.of());
        }
        if (!current.publicKey().equals(usage.publicKey())) {
          return new Registration(Acceptance.REVISION_CONFLICT, List.of());
        }
        if (usage.revision() < current.revision()
            || (usage.revision() == current.revision() && !current.equals(usage))) {
          return new Registration(Acceptance.REVISION_CONFLICT, List.of());
        }
        if (usage.revision() == current.revision()) {
          return registration(entry, Acceptance.UNCHANGED);
        }
      }
      Map<UUID, Pending> next = new LinkedHashMap<>();
      for (IdeBrowserUseView view : usage.views()) {
        if (!view.bound()) {
          Pending previous = entry.pending.get(view.viewId());
          next.put(
              view.viewId(),
              previous != null && previous.view.equals(view)
                  ? previous
                  : new Pending(view, usage.revision()));
        }
      }
      entry.pending = next;
      entry.usage = usage;
      return registration(entry, Acceptance.ACCEPTED);
    }
  }

  private static Registration registration(Entry entry, Acceptance acceptance) {
    return new Registration(acceptance, entry.pending.values().stream().map(Pending::ack).toList());
  }

  /** 在完整名单与断线共用的锁内裁决；只返回许可，不执行开窗。 */
  public Result claimOpenIntent(Request request) {
    Entry entry = connections.get(request.identity());
    if (entry == null) {
      throw IdeOpenAdmission.staleBinding();
    }
    synchronized (entry) {
      if (!entry.active
          || entry.usage == null
          || !entry.userId.equals(request.userId())
          || !entry.usage.browserSessionId().equals(request.browserSessionId())) {
        throw IdeOpenAdmission.staleBinding();
      }
      Pending pending = entry.pending.get(request.viewId());
      if (pending == null
          || pending.revision != request.intentRevision()
          || !pending.view.environmentId().equals(request.environmentId())
          || !pending.view.claimId().equals(request.claimId())
          || !pending.view.openIntent().equals(request.intent())) {
        throw IdeOpenAdmission.staleBinding();
      }
      UUID candidate = request.candidateDaemonInstanceId();
      UUID expected = pending.view.openIntent().expectedDaemonInstanceId();
      if (expected != null && !expected.equals(candidate)) {
        throw IdeOpenAdmission.staleBinding();
      }
      if (pending.daemonInstanceId == null) {
        pending.daemonInstanceId = candidate;
        if (!(request.intent() instanceof IdeOpenIntent.Recover)) {
          entry.mutatingEnvironments.add(request.environmentId());
        }
        return new Result(Decision.FIRST, candidate, entry.usage.publicKey());
      }
      if (!pending.daemonInstanceId.equals(candidate)) {
        throw IdeOpenAdmission.staleBinding();
      }
      return new Result(Decision.REPLAY, pending.daemonInstanceId, entry.usage.publicKey());
    }
  }

  /** 当前物理连接通过事件 WebSocket 握手认证的用户。 */
  public Optional<UUID> userId(ConnectionIdentity identity) {
    Objects.requireNonNull(identity, "identity");
    Entry entry = connections.get(identity);
    if (entry == null) {
      return Optional.empty();
    }
    synchronized (entry) {
      return entry.active ? Optional.of(entry.userId) : Optional.empty();
    }
  }

  /** 当前连接已确认的完整列表。 */
  public Optional<IdeBrowserUse> usage(ConnectionIdentity identity) {
    Objects.requireNonNull(identity, "identity");
    Entry entry = connections.get(identity);
    if (entry == null) {
      return Optional.empty();
    }
    synchronized (entry) {
      if (!entry.active) {
        return Optional.empty();
      }
      return Optional.ofNullable(entry.usage);
    }
  }

  /** 在指定活动连接的固定 browser session 中查找完全相同的打开/恢复意图。 */
  public Optional<IdeBrowserUseView> findExactIntent(
      ConnectionIdentity identity,
      UUID browserSessionId,
      EnvironmentId environmentId,
      UUID viewId,
      UUID claimId) {
    Objects.requireNonNull(browserSessionId, "browserSessionId");
    Objects.requireNonNull(environmentId, "environmentId");
    Objects.requireNonNull(viewId, "viewId");
    Objects.requireNonNull(claimId, "claimId");
    return usage(identity)
        .filter(usage -> usage.browserSessionId().equals(browserSessionId))
        .flatMap(usage -> usage.findExactIntent(environmentId, viewId, claimId));
  }

  /** 指定活动连接/browser session 中仍可用于续租的持有项。 */
  public Optional<IdeBrowserUse> activeBoundProofs(
      ConnectionIdentity identity, UUID browserSessionId) {
    Objects.requireNonNull(browserSessionId, "browserSessionId");
    Entry entry = connections.get(identity);
    if (entry == null) {
      return Optional.empty();
    }
    synchronized (entry) {
      if (!entry.active
          || entry.usage == null
          || !entry.usage.browserSessionId().equals(browserSessionId)) {
        return Optional.empty();
      }
      return entry
          .usage
          .activeBoundProofs()
          .map(proofs -> proofs.withLoginSessionId(entry.loginSessionId));
    }
  }
}
