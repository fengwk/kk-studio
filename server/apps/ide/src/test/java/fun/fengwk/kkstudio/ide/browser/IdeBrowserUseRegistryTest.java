package fun.fengwk.kkstudio.ide.browser;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.ide.browser.IdeBrowserUseRegistry.Acceptance;
import fun.fengwk.kkstudio.ide.browser.IdeBrowserUseRegistry.IntentRevision;
import fun.fengwk.kkstudio.ide.browser.IdeOpenAdmission.Decision;
import fun.fengwk.kkstudio.ide.browser.IdeOpenAdmission.Request;
import fun.fengwk.kkstudio.ide.browser.IdeOpenAdmission.Result;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/** 意图：本地登记严格绑定物理连接 generation/document，并按 revision 幂等或原子替换。 */
class IdeBrowserUseRegistryTest {

  private static final UUID EVENT_NODE = UUID.fromString("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa");
  private static final UUID CONNECTION = UUID.fromString("bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb");
  private static final UUID USER = UUID.fromString("88888888-8888-8888-8888-888888888888");
  private static final ConnectionIdentity IDENTITY = new ConnectionIdentity(EVENT_NODE, CONNECTION);
  private static final UUID DOCUMENT = UUID.fromString("11111111-1111-1111-1111-111111111111");
  private static final UUID OTHER_DOCUMENT =
      UUID.fromString("22222222-2222-2222-2222-222222222222");
  private static final EnvironmentId ENVIRONMENT =
      EnvironmentId.parse("33333333-3333-3333-3333-333333333333");
  private static final UUID VIEW = UUID.fromString("44444444-4444-4444-4444-444444444444");
  private static final UUID OTHER_VIEW = UUID.fromString("55555555-5555-5555-5555-555555555555");
  private static final UUID CLAIM = UUID.fromString("66666666-6666-6666-6666-666666666666");
  private static final UUID OTHER_CLAIM = UUID.fromString("77777777-7777-7777-7777-777777777777");
  private static final UUID LOGIN_SESSION = UUID.fromString("abababab-abab-4bab-8bab-abababababab");
  private static final String PUBLIC_KEY = "B".repeat(42) + "A";

  private final IdeBrowserUseRegistry registry =
      new IdeBrowserUseRegistry((environmentId, identity) -> {});

  @Test
  void unregisterOnlyDeletesItsOwnGeneration() {
    long first = registry.register(IDENTITY, USER, LOGIN_SESSION);
    registry.unregister(IDENTITY, first + 1);
    assertTrue(registry.usage(IDENTITY).isEmpty());

    assertEquals(Acceptance.ACCEPTED, accept(first, usage(1, intent())));
    registry.unregister(IDENTITY, first + 1);
    assertTrue(registry.usage(IDENTITY).isPresent(), "stale close must not delete live generation");

    registry.unregister(IDENTITY, first);
    assertTrue(registry.usage(IDENTITY).isEmpty());
    long second = registry.register(IDENTITY, USER, LOGIN_SESSION);
    assertTrue(second > first);
    assertEquals(Acceptance.ACCEPTED, accept(second, usage(2, intent())));
    registry.unregister(IDENTITY, first);
    assertTrue(
        registry.usage(IDENTITY).isPresent(), "old generation must not delete re-registered");
    registry.unregister(IDENTITY, second);
    assertTrue(registry.usage(IDENTITY).isEmpty());
  }

  @Test
  void registrationRequiresAuthenticatedLoginSession() {
    assertThrows(NullPointerException.class, () -> registry.register(IDENTITY, USER, null));
  }

  @Test
  void rejectsDuplicateActiveConnectionIdentity() {
    registry.register(IDENTITY, USER, LOGIN_SESSION);
    assertThrows(
        IllegalStateException.class, () -> registry.register(IDENTITY, USER, LOGIN_SESSION));
  }

  @Test
  void documentIsFixedPerConnection() {
    long generation = registry.register(IDENTITY, USER, LOGIN_SESSION);
    assertEquals(Acceptance.ACCEPTED, accept(generation, usage(1, intent())));

    assertEquals(
        Acceptance.BROWSER_SESSION_MISMATCH,
        accept(generation, new IdeBrowserUse(OTHER_DOCUMENT, 2, List.of(), PUBLIC_KEY)));
    assertEquals(DOCUMENT, registry.usage(IDENTITY).orElseThrow().browserSessionId());
  }

  @Test
  void sameRevisionIsIdempotentOnlyForIdenticalCanonicalContent() {
    long generation = registry.register(IDENTITY, USER, LOGIN_SESSION);
    IdeBrowserUseView first = intent();
    IdeBrowserUseView second = pending(OTHER_VIEW, OTHER_CLAIM, new IdeOpenIntent.Create(null));
    IdeBrowserUse original = usage(2, first, second);
    assertEquals(Acceptance.ACCEPTED, accept(generation, original));

    // 输入顺序不同但集合内容相同：规范化后仍是同一 revision 的相同内容。
    assertEquals(Acceptance.UNCHANGED, accept(generation, usage(2, second, first)));
    assertEquals(
        Acceptance.REVISION_CONFLICT,
        accept(generation, usage(2, pending(VIEW, OTHER_CLAIM, new IdeOpenIntent.Create(null)))));
    assertEquals(Acceptance.REVISION_CONFLICT, accept(generation, usage(1, first)));
    assertEquals(
        Acceptance.REVISION_CONFLICT,
        accept(
            generation,
            new IdeBrowserUse(DOCUMENT, 3, List.of(first, second), "C".repeat(42) + "A")));
    assertEquals(original.publicKey(), registry.usage(IDENTITY).orElseThrow().publicKey());
  }

  @Test
  void higherRevisionAtomicallyReplacesTheWholeList() {
    long generation = registry.register(IDENTITY, USER, LOGIN_SESSION);
    accept(generation, usage(1, intent()));
    IdeBrowserUseView bound = new IdeBrowserUseView(ENVIRONMENT, VIEW, CLAIM, 9L);

    assertEquals(Acceptance.ACCEPTED, accept(generation, usage(2, bound)));
    IdeBrowserUse current = registry.usage(IDENTITY).orElseThrow();
    assertEquals(2, current.revision());
    assertEquals(9L, current.views().getFirst().bindingEpoch());

    // 低 revision 即使内容相同也不能回退状态。
    assertEquals(Acceptance.REVISION_CONFLICT, accept(generation, usage(1, intent())));
    assertEquals(2, registry.usage(IDENTITY).orElseThrow().revision());
  }

  @Test
  void claimReturnsThePublicKeyFromItsAcceptedIdeUseRegistration() {
    long generation = registry.register(IDENTITY, USER, LOGIN_SESSION);
    IdeOpenIntent openIntent = new IdeOpenIntent.Create(null);
    IdeBrowserUse usage =
        new IdeBrowserUse(DOCUMENT, 1, List.of(pending(VIEW, CLAIM, openIntent)), PUBLIC_KEY);
    registry.accept(IDENTITY, generation, usage);

    Result result = registry.claimOpenIntent(admission(1, openIntent, UUID.randomUUID()));

    assertEquals(PUBLIC_KEY, result.publicKey());
  }

  @Test
  void exactIntentRequiresLiveConnectionDocumentAndAllClaimFields() {
    long generation = registry.register(IDENTITY, USER, LOGIN_SESSION);
    accept(generation, usage(1, intent()));

    assertTrue(registry.findExactIntent(IDENTITY, DOCUMENT, ENVIRONMENT, VIEW, CLAIM).isPresent());
    assertTrue(
        registry.findExactIntent(IDENTITY, OTHER_DOCUMENT, ENVIRONMENT, VIEW, CLAIM).isEmpty());
    assertTrue(
        registry.findExactIntent(IDENTITY, DOCUMENT, ENVIRONMENT, VIEW, OTHER_CLAIM).isEmpty());
    assertTrue(
        registry.findExactIntent(IDENTITY, DOCUMENT, ENVIRONMENT, OTHER_VIEW, CLAIM).isEmpty());

    registry.unregister(IDENTITY, generation);
    assertTrue(registry.findExactIntent(IDENTITY, DOCUMENT, ENVIRONMENT, VIEW, CLAIM).isEmpty());
  }

  @Test
  void activeBoundProofsCarryAuthenticatedLoginSessionIdentity() {
    long generation = registry.register(IDENTITY, USER, LOGIN_SESSION);
    accept(generation, usage(1, new IdeBrowserUseView(ENVIRONMENT, VIEW, CLAIM, 7L)));

    IdeBrowserUse proofs = registry.activeBoundProofs(IDENTITY, DOCUMENT).orElseThrow();

    assertEquals(LOGIN_SESSION, proofs.loginSessionId());
  }

  @Test
  void activeBoundProofsExcludeIntentsWithoutEpoch() {
    long generation = registry.register(IDENTITY, USER, LOGIN_SESSION);
    accept(generation, usage(1, intent()));
    assertTrue(registry.activeBoundProofs(IDENTITY, DOCUMENT).isEmpty());

    IdeBrowserUseView bound = new IdeBrowserUseView(ENVIRONMENT, OTHER_VIEW, CLAIM, 3L);
    accept(generation, usage(2, bound, intent()));
    IdeBrowserUse proofs = registry.activeBoundProofs(IDENTITY, DOCUMENT).orElseThrow();
    assertEquals(1, proofs.views().size());
    assertEquals(OTHER_VIEW, proofs.views().getFirst().viewId());

    IdeBrowserUse empty = new IdeBrowserUse(DOCUMENT, 3, List.of(), PUBLIC_KEY);
    assertEquals(Acceptance.ACCEPTED, accept(generation, empty));
    assertTrue(registry.activeBoundProofs(IDENTITY, DOCUMENT).isEmpty());
  }

  @Test
  void closedGenerationCannotAcceptFurtherUsage() {
    long generation = registry.register(IDENTITY, USER, LOGIN_SESSION);
    registry.unregister(IDENTITY, generation);
    assertEquals(Acceptance.DISCONNECTED, accept(generation, usage(1, intent())));
    assertFalse(registry.usage(IDENTITY).isPresent());
  }

  /** 两个并发调用只能产生一个 FIRST；刷新其他项不会重置同一 pending 的许可。 */
  @Test
  void onlyOneCallerPinsAnInstanceAndIdenticalPendingSurvivesListUpdates() throws Exception {
    long generation = registry.register(IDENTITY, USER, LOGIN_SESSION);
    IdeOpenIntent operation = new IdeOpenIntent.Create(" /exact directory ");
    IdeBrowserUseView pending = pending(VIEW, CLAIM, operation);
    UUID daemon = UUID.randomUUID();
    Request request = admission(3, operation, daemon);
    var initial = registry.accept(IDENTITY, generation, usage(3, pending));
    assertEquals(List.of(new IntentRevision(VIEW, CLAIM, 3)), initial.intents());
    assertEquals(
        initial.intents(), registry.accept(IDENTITY, generation, usage(3, pending)).intents());

    CountDownLatch ready = new CountDownLatch(2);
    CountDownLatch start = new CountDownLatch(1);
    try (var workers = Executors.newFixedThreadPool(2)) {
      var first = workers.submit(() -> claimTogether(request, ready, start));
      var second = workers.submit(() -> claimTogether(request, ready, start));
      boolean bothReady = ready.await(5, TimeUnit.SECONDS);
      start.countDown();
      assertTrue(bothReady);
      assertEquals(
          Set.of(
              new Result(Decision.FIRST, daemon, PUBLIC_KEY),
              new Result(Decision.REPLAY, daemon, PUBLIC_KEY)),
          Set.copyOf(List.of(first.get(5, TimeUnit.SECONDS), second.get(5, TimeUnit.SECONDS))));
    }

    var bound = new IdeBrowserUseView(ENVIRONMENT, OTHER_VIEW, OTHER_CLAIM, 12L);
    assertEquals(
        initial.intents(),
        registry.accept(IDENTITY, generation, usage(8, pending, bound)).intents());
    rejects(admission(8, operation, daemon));
    rejects(admission(3, operation, UUID.randomUUID()));
    assertEquals(
        new Result(Decision.REPLAY, daemon, PUBLIC_KEY), registry.claimOpenIntent(request));
  }

  /** 修改输入、撤回、转为绑定以及断开连接都不能复活旧许可。 */
  @Test
  void replacingOrWithdrawingPendingAndDisconnectRevokeItsCredential() {
    long generation = registry.register(IDENTITY, USER, LOGIN_SESSION);
    IdeOpenIntent original = new IdeOpenIntent.Create(" /root ");
    IdeOpenIntent modified = new IdeOpenIntent.Create("/root");
    UUID daemon = UUID.randomUUID();
    Request first = admission(1, original, daemon);
    accept(generation, usage(1, pending(VIEW, CLAIM, original)));
    rejects(admission(1, modified, daemon));
    assertEquals(Decision.FIRST, registry.claimOpenIntent(first).decision());

    assertEquals(
        List.of(new IntentRevision(VIEW, CLAIM, 2)),
        registry.accept(IDENTITY, generation, usage(2, pending(VIEW, CLAIM, modified))).intents());
    rejects(first);
    Request second = admission(2, modified, daemon);
    assertEquals(Decision.FIRST, registry.claimOpenIntent(second).decision());
    accept(generation, usage(3));
    rejects(second);

    assertEquals(
        List.of(new IntentRevision(VIEW, CLAIM, 4)),
        registry.accept(IDENTITY, generation, usage(4, pending(VIEW, CLAIM, modified))).intents());
    rejects(second);
    Request third = admission(4, modified, daemon);
    assertEquals(Decision.FIRST, registry.claimOpenIntent(third).decision());
    assertTrue(
        registry
            .accept(
                IDENTITY, generation, usage(5, new IdeBrowserUseView(ENVIRONMENT, VIEW, CLAIM, 9L)))
            .intents()
            .isEmpty());
    rejects(third);

    accept(generation, usage(6, pending(VIEW, CLAIM, original)));
    Request last = admission(6, original, daemon);
    assertEquals(Decision.FIRST, registry.claimOpenIntent(last).decision());
    registry.unregister(IDENTITY, generation);
    rejects(last);
  }

  /** Recover-only environments are omitted and close publishes each admitted target once. */
  @Test
  void connectionEndPublishesDistinctEnvironmentsFromFirstMutatingAdmissionsOnly() {
    List<String> published = new ArrayList<>();
    IdeBrowserUseRegistry trackedRegistry =
        new IdeBrowserUseRegistry(
            (environmentId, identity) ->
                published.add(
                    environmentId + ":" + identity.eventNodeId() + ":" + identity.connectionId()));
    EnvironmentId otherEnvironment = EnvironmentId.parse("99999999-9999-9999-9999-999999999999");
    long generation = trackedRegistry.register(IDENTITY, USER, LOGIN_SESSION);
    IdeOpenIntent create = new IdeOpenIntent.Create(null);
    IdeOpenIntent recover = new IdeOpenIntent.Recover(CLAIM, IDENTITY, null, null);
    trackedRegistry.accept(
        IDENTITY,
        generation,
        usage(
            1,
            pending(VIEW, CLAIM, create),
            pending(OTHER_VIEW, OTHER_CLAIM, create),
            new IdeBrowserUseView(
                otherEnvironment,
                UUID.fromString("99999999-9999-9999-9999-999999999998"),
                UUID.fromString("99999999-9999-9999-9999-999999999997"),
                null,
                recover)));
    trackedRegistry.claimOpenIntent(admission(1, create, EVENT_NODE));
    trackedRegistry.claimOpenIntent(
        new Request(
            IDENTITY, USER, DOCUMENT, ENVIRONMENT, OTHER_VIEW, OTHER_CLAIM, 1, create, EVENT_NODE));
    trackedRegistry.claimOpenIntent(
        new Request(
            IDENTITY,
            USER,
            DOCUMENT,
            otherEnvironment,
            UUID.fromString("99999999-9999-9999-9999-999999999998"),
            UUID.fromString("99999999-9999-9999-9999-999999999997"),
            1,
            recover,
            EVENT_NODE));
    trackedRegistry.accept(IDENTITY, generation, usage(2));

    List<EnvironmentId> ended = trackedRegistry.unregister(IDENTITY, generation);
    assertEquals(List.of(ENVIRONMENT), ended);
    assertEquals(List.of(), trackedRegistry.unregister(IDENTITY, generation));
    trackedRegistry.publishConnectionEnded(IDENTITY, ended);
    assertEquals(List.of(ENVIRONMENT + ":" + EVENT_NODE + ":" + CONNECTION), published);
  }

  /** 错误用户、动作、恢复坐标或候选实例都不能提前消费 FIRST. */
  @Test
  void openAdmissionChecksAuthenticatedIdentityAndEveryFrozenResumeInput() {
    long generation = registry.register(IDENTITY, USER, LOGIN_SESSION);
    UUID daemon = UUID.randomUUID();
    IdeOpenIntent operation = new IdeOpenIntent.Resume(daemon, 7L);
    accept(generation, usage(1, pending(VIEW, CLAIM, operation)));

    rejects(
        new Request(
            IDENTITY, UUID.randomUUID(), DOCUMENT, ENVIRONMENT, VIEW, CLAIM, 1, operation, daemon));
    rejects(
        new Request(
            IDENTITY, USER, OTHER_DOCUMENT, ENVIRONMENT, VIEW, CLAIM, 1, operation, daemon));
    rejects(
        new Request(
            IDENTITY, USER, DOCUMENT, ENVIRONMENT, VIEW, OTHER_CLAIM, 1, operation, daemon));
    rejects(admission(1, new IdeOpenIntent.Create(null), daemon));
    rejects(admission(1, new IdeOpenIntent.Resume(daemon, 6L), daemon));
    rejects(admission(1, operation, UUID.randomUUID()));
    assertEquals(
        Decision.FIRST, registry.claimOpenIntent(admission(1, operation, daemon)).decision());
  }

  private Result claimTogether(Request request, CountDownLatch ready, CountDownLatch start)
      throws InterruptedException {
    ready.countDown();
    assertTrue(start.await(5, TimeUnit.SECONDS));
    return registry.claimOpenIntent(request);
  }

  private void rejects(Request request) {
    assertEquals(
        "STALE_BINDING",
        assertThrows(DomainException.class, () -> registry.claimOpenIntent(request)).reason());
  }

  private static Request admission(long revision, IdeOpenIntent operation, UUID candidate) {
    return new Request(
        IDENTITY, USER, DOCUMENT, ENVIRONMENT, VIEW, CLAIM, revision, operation, candidate);
  }

  private Acceptance accept(long generation, IdeBrowserUse usage) {
    return registry.accept(IDENTITY, generation, usage).acceptance();
  }

  private static IdeBrowserUse usage(long revision, IdeBrowserUseView... views) {
    return new IdeBrowserUse(DOCUMENT, revision, List.of(views), PUBLIC_KEY);
  }

  private static IdeBrowserUseView intent() {
    return pending(VIEW, CLAIM, new IdeOpenIntent.Create(null));
  }

  private static IdeBrowserUseView pending(UUID view, UUID claim, IdeOpenIntent operation) {
    return new IdeBrowserUseView(ENVIRONMENT, view, claim, null, operation);
  }
}
