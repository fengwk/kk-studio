package fun.fengwk.kkstudio.ide.gateway;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.ide.gateway.IdeBrowserSessionRegistry.BrowserProof;
import fun.fengwk.kkstudio.ide.view.IdeBrowserSessionBinding;
import fun.fengwk.kkstudio.ide.view.IdeGatewayConstants;
import fun.fengwk.kkstudio.platform.account.StudioAccountService;
import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.account.StudioSessionDigest;
import fun.fengwk.kkstudio.platform.account.dto.StudioRole;
import fun.fengwk.kkstudio.platform.daemon.DaemonConnectionIdentity;

import java.lang.reflect.Field;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/** 意图：SessionRegistry 只管理 cookie 生命周期，按完整绑定身份复用并独立过期，过期与旧 epoch 条目不会无限滞留。 */
class IdeBrowserSessionRegistryTest {

  private static final EnvironmentId ENV =
      EnvironmentId.parse("11111111-1111-1111-1111-111111111111");
  private static final DaemonConnectionIdentity IDENTITY =
      new DaemonConnectionIdentity(ENV, "daemon-1");
  private static final UUID USER_ID = UUID.fromString("77777777-7777-4777-8777-777777777777");
  private static final UUID CHAT_SPACE_ID = UUID.fromString("88888888-8888-4888-8888-888888888888");
  private static final StudioSessionDigest DIGEST = new StudioSessionDigest("a".repeat(64));
  private static final String STUDIO_ORIGIN = "https://studio.example.com";
  private static final String IDE_ORIGIN = "https://ide.example.com";

  private IdeBrowserSessionRegistry registry() {
    return registry(new MutableClock(Instant.parse("2026-01-01T00:00:00Z")), Duration.ofHours(1));
  }

  private IdeBrowserSessionRegistry registry(Clock clock, Duration sessionTtl) {
    return new IdeBrowserSessionRegistry(
        new SecureRandom(), clock, sessionTtl, mock(StudioAccountService.class));
  }

  private static String open(
      IdeBrowserSessionRegistry registry,
      DaemonConnectionIdentity identity,
      String viewId,
      long epoch,
      String workspace,
      UUID userId) {
    return open(registry, identity, viewId, epoch, workspace, userId, null);
  }

  private static String open(
      IdeBrowserSessionRegistry registry,
      DaemonConnectionIdentity identity,
      String viewId,
      long epoch,
      String workspace,
      UUID userId,
      UUID chatSpaceId) {
    return registry.open(
        new IdeBrowserSessionBinding(
            identity,
            viewId,
            epoch,
            workspace,
            userId,
            chatSpaceId,
            DIGEST,
            STUDIO_ORIGIN,
            IDE_ORIGIN));
  }

  private static IdeBrowserSessionBinding binding(
      DaemonConnectionIdentity identity, String viewId, long epoch, String workspace, UUID userId) {
    return binding(identity, viewId, epoch, workspace, userId, null);
  }

  private static IdeBrowserSessionBinding binding(
      DaemonConnectionIdentity identity,
      String viewId,
      long epoch,
      String workspace,
      UUID userId,
      UUID chatSpaceId) {
    return new IdeBrowserSessionBinding(
        identity, viewId, epoch, workspace, userId, chatSpaceId, DIGEST, STUDIO_ORIGIN, IDE_ORIGIN);
  }

  /** 浏览器证明进入日志或异常信息时只显示来源，不得带出会话 Cookie。 */
  @Test
  void browserProofTextHidesTheSessionCookie() {
    BrowserProof proof = new BrowserProof("https://ide.example", "session-cookie-value");

    assertEquals("BrowserProof[origin=https://ide.example, cookie=<redacted>]", proof.toString());
  }

  @Test
  void provenSessionChecksLiveAccountSessionIdeAuthorityAndViewCookie() {
    StudioAccountService accounts = mock(StudioAccountService.class);
    StudioPrincipal principal = new StudioPrincipal(USER_ID, "test", StudioRole.USER);
    when(accounts.authenticateByDigest(DIGEST)).thenReturn(Optional.of(principal));
    IdeBrowserSessionRegistry registry =
        new IdeBrowserSessionRegistry(
            new SecureRandom(), Clock.systemUTC(), Duration.ofHours(1), accounts);
    String token =
        open(
            registry,
            IDENTITY,
            "22222222-2222-4222-8222-222222222222",
            1L,
            "/workspace",
            USER_ID,
            CHAT_SPACE_ID);
    MockHttpServletRequest request =
        browserRequest("ide.example.com", "https://ide.example.com", token);

    IdeBrowserSessionBinding expected =
        registry.lookup(token, ENV, "22222222-2222-4222-8222-222222222222").orElseThrow();
    assertEquals(
        expected,
        registry.provenSession(
            ENV,
            UUID.fromString("22222222-2222-4222-8222-222222222222"),
            BrowserProof.of(request)));
    assertFalse(expected.toString().contains(DIGEST.value()));

    MockHttpServletRequest noOrigin = browserRequest("ide.example.com", null, token);
    assertEquals(
        registry.lookup(token, ENV, "22222222-2222-4222-8222-222222222222").orElseThrow(),
        registry.provenSession(
            ENV,
            UUID.fromString("22222222-2222-4222-8222-222222222222"),
            BrowserProof.of(noOrigin)));
    MockHttpServletRequest wrongIdeAuthority =
        browserRequest("other-ide.example.com", "https://ide.example.com", token);
    assertEquals(
        null,
        registry.provenSession(
            ENV,
            UUID.fromString("22222222-2222-4222-8222-222222222222"),
            BrowserProof.of(wrongIdeAuthority)));

    when(accounts.authenticateByDigest(DIGEST)).thenReturn(Optional.empty());
    assertEquals(
        null,
        registry.provenSession(
            ENV,
            UUID.fromString("22222222-2222-4222-8222-222222222222"),
            BrowserProof.of(request)));
  }

  private static MockHttpServletRequest browserRequest(String host, String origin, String token) {
    MockHttpServletRequest request = new MockHttpServletRequest();
    request.setScheme("https");
    request.setServerName(host);
    request.setServerPort(443);
    if (origin != null) {
      request.addHeader("Origin", origin);
    }
    request.setCookies(new Cookie(IdeGatewayConstants.SESSION_COOKIE_NAME, token));
    return request;
  }

  @Test
  void bindingRequiresDigestAndBothOrigins() {
    assertThrows(
        NullPointerException.class,
        () ->
            new IdeBrowserSessionBinding(
                IDENTITY,
                UUID.randomUUID().toString(),
                1L,
                "/workspace",
                USER_ID,
                null,
                null,
                STUDIO_ORIGIN,
                IDE_ORIGIN));
    assertThrows(IllegalArgumentException.class, () -> new StudioSessionDigest("raw-token"));
    assertThrows(
        NullPointerException.class,
        () ->
            new IdeBrowserSessionBinding(
                IDENTITY,
                UUID.randomUUID().toString(),
                1L,
                "/workspace",
                USER_ID,
                null,
                DIGEST,
                null,
                IDE_ORIGIN));
    assertThrows(
        NullPointerException.class,
        () ->
            new IdeBrowserSessionBinding(
                IDENTITY,
                UUID.randomUUID().toString(),
                1L,
                "/workspace",
                USER_ID,
                null,
                DIGEST,
                STUDIO_ORIGIN,
                null));
  }

  @Test
  void bindingRequiresPositiveBindingEpoch() {
    assertThrows(
        IllegalArgumentException.class,
        () -> binding(IDENTITY, UUID.randomUUID().toString(), 0L, "/workspace", USER_ID),
        "cookie 会话不得接受非正 bindingEpoch");
  }

  @Test
  void lifecycleLookupAndExpiry() {
    MutableClock clock = new MutableClock(Instant.parse("2026-01-01T00:00:00Z"));
    IdeBrowserSessionRegistry registry = registry(clock, Duration.ofHours(1));
    String viewId = UUID.randomUUID().toString();

    String token = open(registry, IDENTITY, viewId, 1L, "/workspace", USER_ID);
    assertNotNull(token);
    Optional<IdeBrowserSessionBinding> session = registry.lookup(token, ENV, viewId);
    assertTrue(session.isPresent());
    assertEquals(ENV, session.get().identity().environmentId());
    assertEquals("/workspace", session.get().workspacePath());

    clock.advance(Duration.ofHours(2));
    assertFalse(registry.lookup(token, ENV, viewId).isPresent());
  }

  @Test
  void sameBindingReusesTokenAndDifferentEpochGetsNewToken() {
    IdeBrowserSessionRegistry registry = registry();
    String viewId = UUID.randomUUID().toString();

    String first = open(registry, IDENTITY, viewId, 1L, "/workspace", USER_ID);
    String same = open(registry, IDENTITY, viewId, 1L, "/workspace", USER_ID);
    String nextEpoch = open(registry, IDENTITY, viewId, 2L, "/workspace", USER_ID);

    assertEquals(first, same);
    assertNotEquals(first, nextEpoch);
    assertFalse(
        registry.lookup(first, ENV, viewId).isPresent(),
        "同一 view 换代后旧 epoch 的 cookie 不再登记，避免历史 epoch 永久滞留");
    assertTrue(registry.lookup(nextEpoch, ENV, viewId).isPresent());
  }

  @Test
  void sessionCookieBindingRetainsItsSpaceAndCannotBeReusedInAnotherScope() {
    IdeBrowserSessionRegistry registry = registry();
    String viewId = UUID.randomUUID().toString();
    String token = open(registry, IDENTITY, viewId, 1L, "/workspace", USER_ID, CHAT_SPACE_ID);

    assertEquals(CHAT_SPACE_ID, registry.lookup(token, ENV, viewId).orElseThrow().chatSpaceId());
    assertThrows(
        IllegalStateException.class,
        () -> open(registry, IDENTITY, viewId, 1L, "/workspace", USER_ID, null));
    assertThrows(
        IllegalStateException.class,
        () -> open(registry, IDENTITY, viewId, 1L, "/elsewhere", USER_ID, null));
  }

  @Test
  void invalidationRequiresTheExactBindingAndRemovesItsTokenAndIndex() {
    IdeBrowserSessionRegistry registry = registry();
    String viewId = UUID.randomUUID().toString();
    String token = open(registry, IDENTITY, viewId, 1L, "/workspace", USER_ID, CHAT_SPACE_ID);
    IdeBrowserSessionBinding binding = registry.lookup(token, ENV, viewId).orElseThrow();
    IdeBrowserSessionBinding wrongBinding =
        binding(IDENTITY, viewId, 1L, "/workspace", UUID.randomUUID(), CHAT_SPACE_ID);

    assertFalse(registry.invalidate(token, wrongBinding));
    assertTrue(registry.lookup(token, ENV, viewId).isPresent());
    assertTrue(registry.invalidate(token, binding));
    assertFalse(registry.lookup(token, ENV, viewId).isPresent());
    assertFalse(registry.invalidate(token, binding));
  }

  @Test
  void renewalRequiresTheCurrentPersonalBinding() {
    // A stale epoch or a shared-space binding cannot extend a personal cookie's lifetime.
    MutableClock clock = new MutableClock(Instant.parse("2026-01-01T00:00:00Z"));
    Duration ttl = Duration.ofHours(1);
    IdeBrowserSessionRegistry registry = registry(clock, ttl);
    String viewId = UUID.randomUUID().toString();
    String token = open(registry, IDENTITY, viewId, 2L, "/workspace", USER_ID);
    var stale = binding(IDENTITY, viewId, 1L, "/workspace", USER_ID);
    var shared = binding(IDENTITY, viewId, 2L, "/workspace", USER_ID, CHAT_SPACE_ID);
    var current = binding(IDENTITY, viewId, 2L, "/workspace", USER_ID);
    Instant originalExpiry = clock.instant().plus(ttl);
    clock.advance(Duration.ofMinutes(30));

    assertTrue(registry.renew(token, stale).isEmpty());
    assertTrue(registry.renew(token, shared).isEmpty());
    assertEquals(
        originalExpiry, registry.inspect(token, ENV, viewId).orElseThrow().timing().expiresAt());
    var renewed = registry.renew(token, current).orElseThrow();
    assertEquals(clock.instant().plus(ttl), renewed.expiresAt());
    assertEquals(renewed, registry.inspect(token, ENV, viewId).orElseThrow().timing());
  }

  @Test
  void lookupIsScopedByEnvironmentViewAndKnownToken() {
    IdeBrowserSessionRegistry registry = registry();
    String viewId = UUID.randomUUID().toString();
    String token = open(registry, IDENTITY, viewId, 1L, "/workspace", USER_ID);
    EnvironmentId otherEnv = EnvironmentId.parse("22222222-2222-2222-2222-222222222222");

    assertFalse(registry.lookup("unknown", ENV, viewId).isPresent());
    assertFalse(registry.lookup(token, otherEnv, viewId).isPresent());
    assertFalse(registry.lookup(token, ENV, UUID.randomUUID().toString()).isPresent());
  }

  @Test
  void expiredSameBindingGetsFreshToken() {
    MutableClock clock = new MutableClock(Instant.parse("2026-01-01T00:00:00Z"));
    IdeBrowserSessionRegistry registry = registry(clock, Duration.ofHours(1));
    String viewId = UUID.randomUUID().toString();
    String first = open(registry, IDENTITY, viewId, 1L, "/workspace", USER_ID);

    clock.advance(Duration.ofHours(2));
    String renewed = open(registry, IDENTITY, viewId, 1L, "/workspace", USER_ID);

    assertNotEquals(first, renewed, "过期会话不复用旧 cookie 值");
    assertFalse(registry.lookup(first, ENV, viewId).isPresent());
    assertTrue(registry.lookup(renewed, ENV, viewId).isPresent());
  }

  @Test
  void staleEpochEntriesOfSameViewAreReclaimedAndCountStaysBounded() throws Exception {
    IdeBrowserSessionRegistry registry = registry();
    String viewId = UUID.randomUUID().toString();
    String previous = null;

    for (long epoch = 1L; epoch <= 20L; epoch++) {
      String token = open(registry, IDENTITY, viewId, epoch, "/workspace", USER_ID);
      if (previous != null) {
        assertFalse(
            registry.lookup(previous, ENV, viewId).isPresent(),
            "epoch " + epoch + " 打开后 epoch " + (epoch - 1) + " 的条目应被回收");
      }
      assertEquals(1, sessionCount(registry), "同一 view 只保留当前 epoch 一条会话");
      assertEquals(tokenBySessionKeyCount(registry), sessionCount(registry), "两个索引必须同步清理");
      assertTrue(registry.lookup(token, ENV, viewId).isPresent(), "当前 epoch 仍可用");
      previous = token;
    }
  }

  @Test
  void expiredEntriesOfAbandonedViewsAreReclaimedOnNextOpen() throws Exception {
    MutableClock clock = new MutableClock(Instant.parse("2026-01-01T00:00:00Z"));
    IdeBrowserSessionRegistry registry = registry(clock, Duration.ofHours(1));
    String abandonedView = UUID.randomUUID().toString();
    String abandoned = open(registry, IDENTITY, abandonedView, 1L, "/workspace", USER_ID);
    assertTrue(registry.lookup(abandoned, ENV, abandonedView).isPresent());

    clock.advance(Duration.ofHours(2));
    String currentView = UUID.randomUUID().toString();
    String current = open(registry, IDENTITY, currentView, 1L, "/workspace", USER_ID);

    assertEquals(1, sessionCount(registry), "过期条目不参与任何后续授权，应在下一次 open 时回收");
    assertEquals(tokenBySessionKeyCount(registry), sessionCount(registry), "两个索引必须同步清理");
    assertTrue(registry.lookup(current, ENV, currentView).isPresent());
  }

  @Test
  void staleEpochOpenDoesNotRevokeNewerSession() {
    IdeBrowserSessionRegistry registry = registry();
    String viewId = UUID.randomUUID().toString();

    String current = open(registry, IDENTITY, viewId, 2L, "/workspace", USER_ID);
    open(registry, IDENTITY, viewId, 1L, "/workspace", USER_ID);

    assertTrue(
        registry.lookup(current, ENV, viewId).isPresent(), "迟到的旧 epoch 不能再撤销新 epoch 已签发的 cookie");
  }

  private static int sessionCount(IdeBrowserSessionRegistry registry) throws Exception {
    return mapSize(registry, "sessions");
  }

  private static int tokenBySessionKeyCount(IdeBrowserSessionRegistry registry) throws Exception {
    return mapSize(registry, "tokenBySessionKey");
  }

  /** 条目数上界是本类唯一的内存契约，公开 API 只能观察单个 token，因此这里直接读内部索引。 */
  private static int mapSize(IdeBrowserSessionRegistry registry, String fieldName)
      throws Exception {
    Field field = IdeBrowserSessionRegistry.class.getDeclaredField(fieldName);
    field.setAccessible(true);
    return ((Map<?, ?>) field.get(registry)).size();
  }

  /** 可推进的测试时钟。 */
  private static final class MutableClock extends Clock {

    private Instant instant;

    private MutableClock(Instant instant) {
      this.instant = instant;
    }

    private void advance(Duration duration) {
      instant = instant.plus(duration);
    }

    @Override
    public ZoneId getZone() {
      return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(ZoneId zone) {
      return this;
    }

    @Override
    public Instant instant() {
      return instant;
    }
  }
}
