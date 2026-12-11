package fun.fengwk.kkstudio.ide.gateway;

import jakarta.servlet.http.HttpServletRequest;
import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.ide.view.IdeViewSnapshotStore;
import fun.fengwk.kkstudio.platform.account.StudioAccountService;
import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.daemon.server.DaemonConnectionIdentity;

import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * IDE 浏览器 cookie 会话登记。
 *
 * <p>cookie 严格绑定 Environment + Daemon 实例 + viewId + bindingEpoch，并只通过 view 作用域 Path 下发。本类只管理一次性
 * bootstrap 之后的 cookie 生命周期；视图是否存在、是否仍属于该 epoch 与 workspace 完全由 {@link IdeViewSnapshotStore}
 * 的唯一权威快照裁决。签发新 cookie 时回收已过期条目与同一 view 更旧 epoch 的 条目，条目数不随历史打开次数增长。
 */
@Component
public final class IdeBrowserSessionRegistry {

  /** 一个浏览器 IDE cookie 会话；授权仍需匹配权威快照。 */
  public record Session(
      DaemonConnectionIdentity identity,
      String viewId,
      long bindingEpoch,
      String workspacePath,
      UUID userId,
      @Nullable UUID chatSpaceId,
      @Nullable String studioSessionProof,
      @Nullable String studioOrigin,
      @Nullable String ideOrigin) {

    public Session(
        DaemonConnectionIdentity identity,
        String viewId,
        long bindingEpoch,
        String workspacePath,
        UUID userId,
        @Nullable UUID chatSpaceId) {
      this(identity, viewId, bindingEpoch, workspacePath, userId, chatSpaceId, null, null, null);
    }

    public Session(
        DaemonConnectionIdentity identity,
        String viewId,
        long bindingEpoch,
        String workspacePath,
        UUID userId) {
      this(identity, viewId, bindingEpoch, workspacePath, userId, null, null, null, null);
    }

    public Session {
      identity = Objects.requireNonNull(identity, "identity");
      viewId = Objects.requireNonNull(viewId, "viewId");
      if (bindingEpoch <= 0) {
        throw new IllegalArgumentException("bindingEpoch must be positive");
      }
      workspacePath = Objects.requireNonNull(workspacePath, "workspacePath");
      userId = Objects.requireNonNull(userId, "userId");
    }

    @Override
    public String toString() {
      return "Session[identity="
          + identity
          + ", viewId="
          + viewId
          + ", bindingEpoch="
          + bindingEpoch
          + ", workspacePath="
          + workspacePath
          + ", userId="
          + userId
          + ", chatSpaceId="
          + chatSpaceId
          + ", studioSessionProof=<redacted>, studioOrigin="
          + studioOrigin
          + ", ideOrigin="
          + ideOrigin
          + "]";
    }
  }

  record Timing(Instant serverTime, Instant expiresAt) {}

  record ActiveSession(Session binding, Timing timing) {}

  private static final int TOKEN_BYTES = 32;

  private final SecureRandom random;
  private final Clock clock;
  private final StudioAccountService accounts;
  private final Duration sessionTtl;
  private final Object lock = new Object();
  private final Map<String, SessionState> sessions = new HashMap<>();
  private final Map<SessionKey, String> tokenBySessionKey = new HashMap<>();

  @Autowired
  public IdeBrowserSessionRegistry(StudioAccountService accounts) {
    this(new SecureRandom(), Clock.systemUTC(), IdeGatewayConstants.DEFAULT_SESSION_TTL, accounts);
  }

  public IdeBrowserSessionRegistry(SecureRandom random, Clock clock, Duration sessionTtl) {
    this(random, clock, sessionTtl, null);
  }

  public IdeBrowserSessionRegistry(
      SecureRandom random, Clock clock, Duration sessionTtl, StudioAccountService accounts) {
    this.random = Objects.requireNonNull(random, "random");
    this.accounts = accounts;
    this.clock = Objects.requireNonNull(clock, "clock");
    this.sessionTtl = Objects.requireNonNull(sessionTtl, "sessionTtl");
  }

  /** 为已由权威快照确认的绑定签发/复用 view 作用域 cookie。 */
  public String open(
      DaemonConnectionIdentity identity,
      String viewId,
      long bindingEpoch,
      String workspacePath,
      UUID userId) {
    return open(identity, viewId, bindingEpoch, workspacePath, userId, null, null, null, null);
  }

  public String open(
      DaemonConnectionIdentity identity,
      String viewId,
      long bindingEpoch,
      String workspacePath,
      UUID userId,
      @Nullable UUID chatSpaceId) {
    return open(
        identity, viewId, bindingEpoch, workspacePath, userId, chatSpaceId, null, null, null);
  }

  public String open(
      DaemonConnectionIdentity identity,
      String viewId,
      long bindingEpoch,
      String workspacePath,
      UUID userId,
      @Nullable UUID chatSpaceId,
      @Nullable String studioSessionProof,
      @Nullable String studioOrigin,
      @Nullable String ideOrigin) {
    Objects.requireNonNull(identity, "identity");
    Objects.requireNonNull(viewId, "viewId");
    Objects.requireNonNull(workspacePath, "workspacePath");
    Objects.requireNonNull(userId, "userId");
    if (bindingEpoch <= 0) {
      throw new IllegalArgumentException("bindingEpoch must be positive");
    }
    synchronized (lock) {
      SessionKey key = new SessionKey(identity, viewId, bindingEpoch);
      Instant now = clock.instant();
      reclaim(identity, viewId, bindingEpoch, now);
      String existingToken = tokenBySessionKey.get(key);
      SessionState existing = existingToken == null ? null : sessions.get(existingToken);
      if (existing != null) {
        if (!Objects.equals(existing.binding.chatSpaceId(), chatSpaceId)
            || !Objects.equals(existing.binding.studioSessionProof(), studioSessionProof)
            || !Objects.equals(existing.binding.studioOrigin(), studioOrigin)
            || !Objects.equals(existing.binding.ideOrigin(), ideOrigin)) {
          throw new IllegalStateException("IDE binding authorization scope cannot change");
        }
        if (existing.binding.workspacePath().equals(workspacePath)
            && existing.binding.userId().equals(userId)) {
          existing.expiresAt = now.plus(sessionTtl);
          return existingToken;
        }
      }
      if (existingToken != null) {
        removeSession(existingToken);
      }
      String token = newToken();
      SessionState session =
          new SessionState(
              new Session(
                  identity,
                  viewId,
                  bindingEpoch,
                  workspacePath,
                  userId,
                  chatSpaceId,
                  studioSessionProof,
                  studioOrigin,
                  ideOrigin),
              now.plus(sessionTtl));
      sessions.put(token, session);
      tokenBySessionKey.put(key, token);
      return token;
    }
  }

  public Optional<Session> lookup(String cookieValue, EnvironmentId environmentId, String viewId) {
    synchronized (lock) {
      SessionState state = sessions.get(cookieValue);
      if (state == null) {
        return Optional.empty();
      }
      if (!state.expiresAt.isAfter(clock.instant())) {
        removeSession(cookieValue);
        return Optional.empty();
      }
      return state.belongsTo(environmentId, viewId) ? Optional.of(state.binding) : Optional.empty();
    }
  }

  boolean accountSessionCurrent(String proof, UUID userId) {
    if (accounts == null) {
      return false;
    }
    return accounts
        .authenticate(proof)
        .map(StudioPrincipal::userId)
        .filter(userId::equals)
        .isPresent();
  }

  /** Validates the view cookie, IDE authority and stored live account session. */
  Session provenSession(EnvironmentId environmentId, UUID viewId, HttpServletRequest request) {
    String requestOrigin = IdeGatewayOrigins.requestOrigin(request);
    if (requestOrigin == null) {
      return null;
    }
    String token = sessionCookie(request);
    ActiveSession active = inspect(token, environmentId, viewId.toString()).orElse(null);
    if (active == null) {
      return null;
    }
    Session binding = active.binding();
    if (!requestOrigin.equals(binding.ideOrigin())
        || binding.studioSessionProof() == null
        || accounts == null) {
      return null;
    }
    return accountSessionCurrent(binding.studioSessionProof(), binding.userId()) ? binding : null;
  }

  static String sessionCookie(HttpServletRequest request) {
    var cookies = request.getCookies();
    if (cookies == null) {
      return null;
    }
    String value = null;
    for (var cookie : cookies) {
      if (IdeGatewayConstants.SESSION_COOKIE_NAME.equals(cookie.getName())) {
        if (value != null) {
          return null;
        }
        value = cookie.getValue();
      }
    }
    return value;
  }

  Optional<ActiveSession> inspect(String cookieValue, EnvironmentId environmentId, String viewId) {
    synchronized (lock) {
      SessionState state = sessions.get(cookieValue);
      Instant now = clock.instant();
      if (state == null
          || !state.expiresAt.isAfter(now)
          || !state.belongsTo(environmentId, viewId)) {
        return Optional.empty();
      }
      return Optional.of(new ActiveSession(state.binding, new Timing(now, state.expiresAt)));
    }
  }

  /** 精确撤销仍关联预期绑定的 cookie；迟到的撤销不能删除同 token 的其它会话。 */
  boolean invalidate(String cookieValue, Session expected) {
    Objects.requireNonNull(expected, "expected");
    if (cookieValue == null) {
      return false;
    }
    synchronized (lock) {
      SessionState state = sessions.get(cookieValue);
      if (state == null || !state.binding.equals(expected)) {
        return false;
      }
      removeSession(cookieValue);
      return true;
    }
  }

  /** 核验凭据期间可能到期或已清除；续期只修改仍登记且未到期的原会话。 */
  Optional<Timing> renew(String cookieValue, Session expected) {
    synchronized (lock) {
      SessionState state = sessions.get(cookieValue);
      Instant now = clock.instant();
      if (state == null || !state.expiresAt.isAfter(now) || !state.binding.equals(expected)) {
        return Optional.empty();
      }
      state.expiresAt = now.plus(sessionTtl);
      return Optional.of(new Timing(now, state.expiresAt));
    }
  }

  long maxAgeSeconds() {
    return sessionTtl.toSeconds();
  }

  /**
   * 回收已过期条目与同一 view 更旧 epoch 的条目，避免注册表随历史打开次数单调增长。
   *
   * <p>只回收严格更旧的 epoch：迟到的旧 epoch 打开不能撤销新 epoch 已签发的 cookie。
   */
  private void reclaim(
      DaemonConnectionIdentity identity, String viewId, long bindingEpoch, Instant now) {
    Iterator<Map.Entry<String, SessionState>> iterator = sessions.entrySet().iterator();
    while (iterator.hasNext()) {
      SessionState state = iterator.next().getValue();
      boolean expired = !state.expiresAt.isAfter(now);
      boolean staleEpoch =
          state.binding.bindingEpoch() < bindingEpoch
              && state.binding.identity().equals(identity)
              && state.binding.viewId().equals(viewId);
      if (expired || staleEpoch) {
        iterator.remove();
        tokenBySessionKey.remove(state.key());
      }
    }
  }

  private void removeSession(String token) {
    SessionState removed = sessions.remove(token);
    if (removed != null) {
      tokenBySessionKey.remove(removed.key());
    }
  }

  private String newToken() {
    byte[] bytes = new byte[TOKEN_BYTES];
    random.nextBytes(bytes);
    return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
  }

  private record SessionKey(DaemonConnectionIdentity identity, String viewId, long bindingEpoch) {}

  private static final class SessionState {
    private final Session binding;
    private Instant expiresAt;

    private SessionState(Session binding, Instant expiresAt) {
      this.binding = binding;
      this.expiresAt = expiresAt;
    }

    private boolean belongsTo(EnvironmentId environmentId, String viewId) {
      return binding.identity().environmentId().equals(environmentId)
          && binding.viewId().equals(viewId);
    }

    private SessionKey key() {
      return new SessionKey(binding.identity(), binding.viewId(), binding.bindingEpoch());
    }
  }
}
