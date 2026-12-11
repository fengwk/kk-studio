package fun.fengwk.kkstudio.ide.view;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.google.protobuf.ByteString;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.ide.dto.EnvironmentIdeP2pDTO;
import fun.fengwk.kkstudio.platform.daemon.protocol.Grant;
import fun.fengwk.kkstudio.platform.daemon.protocol.GrantKey;
import fun.fengwk.kkstudio.platform.daemon.server.DaemonConnectionIdentity;
import fun.fengwk.kkstudio.platform.daemon.server.DaemonGrantRegistry;
import fun.fengwk.kkstudio.platform.daemon.server.EnvironmentDaemonServer;
import fun.fengwk.kkstudio.platform.environment.EnvironmentReadyRoute;
import fun.fengwk.kkstudio.platform.environment.EnvironmentService;
import fun.fengwk.kkstudio.platform.settings.SystemSettings;
import fun.fengwk.kkstudio.platform.settings.SystemSettingsSnapshot;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;

class IdeDataGrantServiceTest {

  private static final EnvironmentId ENV =
      EnvironmentId.parse("11111111-1111-4111-8111-111111111111");
  private static final String INSTANCE = "22222222-2222-4222-8222-222222222222";
  private static final UUID USER = UUID.fromString("33333333-3333-4333-8333-333333333333");
  private static final UUID LOGIN_SESSION = UUID.fromString("44444444-4444-4444-8444-444444444444");
  private static final UUID VIEW = UUID.fromString("55555555-5555-4555-8555-555555555555");
  private static final byte[] DAEMON_KEY = new byte[32];
  private static final byte[] FIRST_SUBJECT_KEY = key(1);
  private static final byte[] SECOND_SUBJECT_KEY = key(2);

  @Test
  void openGrantWaitsForDaemonAckAndReturnsTheCurrentTarget() throws Exception {
    Fixture fixture = new Fixture(List.of("stun:stun.cloudflare.com:3478"));
    CompletableFuture<Void> acknowledgement = new CompletableFuture<>();
    CompletableFuture<Void> upsertCalled = new CompletableFuture<>();
    when(fixture.registry.revoke(eq(ENV), eq(INSTANCE), any()))
        .thenReturn(CompletableFuture.completedFuture(null));
    doAnswer(
            invocation -> {
              fixture.upsertedOwner.set(invocation.getArgument(2));
              fixture.upsertedGrant.set(invocation.getArgument(3));
              upsertCalled.complete(null);
              return acknowledgement;
            })
        .when(fixture.registry)
        .upsert(eq(ENV), eq(INSTANCE), any(), any());

    var executor = Executors.newSingleThreadExecutor();
    try {
      var result =
          executor.submit(
              () ->
                  fixture.service.issue(
                      fixture.identity, USER, LOGIN_SESSION, VIEW, 7L, encode(FIRST_SUBJECT_KEY)));
      upsertCalled.get(2, TimeUnit.SECONDS);
      assertFalse(result.isDone(), "the target response must wait for GRANT_ACK");
      acknowledgement.complete(null);
      IdeDataGrantService.Target target = result.get(2, TimeUnit.SECONDS);

      assertEquals(encode(DAEMON_KEY), target.daemonPublicKey());
      assertEquals(
          new EnvironmentIdeP2pDTO(List.of("stun:stun.cloudflare.com:3478")), target.p2p());
      var grant = fixture.upsertedGrant.get();
      assertEquals(encode(FIRST_SUBJECT_KEY), encode(grant.getKey().getSubjectKey().toByteArray()));
      assertEquals("ide-data", grant.getKey().getStreamType());
      assertEquals(VIEW.toString(), grant.getKey().getReference());
      assertEquals(7L, grant.getBindingEpoch());
      assertEquals(LOGIN_SESSION, fixture.upsertedOwner.get().loginSessionId());
      verify(fixture.registry).upsert(eq(ENV), eq(INSTANCE), any(), any());
    } finally {
      executor.shutdownNow();
    }
  }

  @Test
  void unavailableReadyRoutePreventsGrantIssuance() {
    Fixture fixture = new Fixture(List.of());
    when(fixture.environmentService.findReadyRoute(ENV)).thenReturn(Optional.empty());

    DomainException error =
        assertThrows(
            DomainException.class,
            () ->
                fixture.service.issue(
                    fixture.identity, USER, LOGIN_SESSION, VIEW, 7L, encode(FIRST_SUBJECT_KEY)));

    assertEquals("DAEMON_NOT_READY", error.reason());
    verify(fixture.environmentService).findReadyRoute(ENV);
    verify(fixture.registry, never()).upsert(eq(ENV), eq(INSTANCE), any(), any());
  }

  @Test
  void replacingSubjectRevokesItsOldBindingBeforeInstallingTheNewGrant() throws Exception {
    Fixture fixture = new Fixture(List.of());
    UUID holderId = holderId(VIEW);
    DaemonGrantRegistry.Owner oldOwner =
        new DaemonGrantRegistry.Owner(USER, LOGIN_SESSION, holderId);
    Grant oldGrant = grant(FIRST_SUBJECT_KEY, 7L);
    DaemonGrantRegistry.Entry oldEntry =
        new DaemonGrantRegistry.Entry(ENV, INSTANCE, oldOwner, oldGrant);
    when(fixture.registry.entries(ENV, INSTANCE)).thenReturn(List.of(oldEntry));
    CompletableFuture<Void> revokeAcknowledgement = new CompletableFuture<>();
    CompletableFuture<Void> revokeStarted = new CompletableFuture<>();
    doAnswer(
            invocation -> {
              revokeStarted.complete(null);
              return revokeAcknowledgement;
            })
        .when(fixture.registry)
        .revoke(eq(ENV), eq(INSTANCE), any());

    var executor = Executors.newSingleThreadExecutor();
    try {
      var result =
          executor.submit(
              () ->
                  fixture.service.issue(
                      fixture.identity, USER, LOGIN_SESSION, VIEW, 8L, encode(SECOND_SUBJECT_KEY)));
      revokeStarted.get(2, TimeUnit.SECONDS);
      verify(fixture.registry, never()).upsert(eq(ENV), eq(INSTANCE), any(), any());
      revokeAcknowledgement.complete(null);
      result.get(2, TimeUnit.SECONDS);
    } finally {
      revokeAcknowledgement.complete(null);
      executor.shutdownNow();
    }

    verify(fixture.registry).setHolderPresent(oldOwner, false);
    @SuppressWarnings("unchecked")
    var predicate =
        ArgumentCaptor.forClass(
            (Class<Predicate<DaemonGrantRegistry.Entry>>) (Class<?>) Predicate.class);
    InOrder grantOrder = inOrder(fixture.registry);
    grantOrder.verify(fixture.registry).revoke(eq(ENV), eq(INSTANCE), predicate.capture());
    grantOrder.verify(fixture.registry).upsert(eq(ENV), eq(INSTANCE), any(), any());
    assertTrue(predicate.getValue().test(oldEntry));
    assertFalse(
        predicate
            .getValue()
            .test(
                new DaemonGrantRegistry.Entry(
                    ENV, INSTANCE, oldOwner, grant(SECOND_SUBJECT_KEY, 8L))));
    assertEquals(
        encode(SECOND_SUBJECT_KEY),
        encode(fixture.upsertedGrant.get().getKey().getSubjectKey().toByteArray()));
    assertEquals(8L, fixture.upsertedGrant.get().getBindingEpoch());
  }

  @Test
  void sameSubjectRebindUpdatesTheGrantEpochWithoutRevokingTheNewBinding() {
    Fixture fixture = new Fixture(List.of());
    DaemonGrantRegistry.Owner owner =
        new DaemonGrantRegistry.Owner(USER, LOGIN_SESSION, holderId(VIEW));
    DaemonGrantRegistry.Entry oldEntry =
        new DaemonGrantRegistry.Entry(ENV, INSTANCE, owner, grant(FIRST_SUBJECT_KEY, 7L));
    when(fixture.registry.entries(ENV, INSTANCE)).thenReturn(List.of(oldEntry));
    when(fixture.registry.revoke(eq(ENV), eq(INSTANCE), any()))
        .thenReturn(CompletableFuture.completedFuture(null));

    fixture.service.issue(
        fixture.identity, USER, LOGIN_SESSION, VIEW, 8L, encode(FIRST_SUBJECT_KEY));

    @SuppressWarnings("unchecked")
    var predicate =
        ArgumentCaptor.forClass(
            (Class<Predicate<DaemonGrantRegistry.Entry>>) (Class<?>) Predicate.class);
    verify(fixture.registry).revoke(eq(ENV), eq(INSTANCE), predicate.capture());
    assertFalse(predicate.getValue().test(oldEntry));
    assertEquals(8L, fixture.upsertedGrant.get().getBindingEpoch());
    assertEquals(
        encode(FIRST_SUBJECT_KEY),
        encode(fixture.upsertedGrant.get().getKey().getSubjectKey().toByteArray()));
  }

  @Test
  void logoutRevokesOwnedGrantsAndPreventsProofRenewalFromReissuingThem() {
    Fixture fixture = new Fixture(List.of());
    fixture.serverReadyIdentity();
    DaemonGrantRegistry.Owner owner =
        new DaemonGrantRegistry.Owner(USER, LOGIN_SESSION, holderId(VIEW));
    Grant grant = grant(FIRST_SUBJECT_KEY, 7L);
    DaemonGrantRegistry.Entry entry = new DaemonGrantRegistry.Entry(ENV, INSTANCE, owner, grant);
    when(fixture.registry.entries(ENV, INSTANCE)).thenReturn(List.of(entry));
    when(fixture.registry.revoke(eq(ENV), eq(INSTANCE), any()))
        .thenReturn(CompletableFuture.completedFuture(null));
    fixture.service.issue(
        fixture.identity, USER, LOGIN_SESSION, VIEW, 7L, encode(FIRST_SUBJECT_KEY));

    fixture.service.revokeLoginSession(LOGIN_SESSION);

    verify(fixture.registry, times(1)).setHolderPresent(owner, false);
    @SuppressWarnings("unchecked")
    var predicates =
        ArgumentCaptor.forClass(
            (Class<Predicate<DaemonGrantRegistry.Entry>>) (Class<?>) Predicate.class);
    verify(fixture.registry, times(2)).revoke(eq(ENV), eq(INSTANCE), predicates.capture());
    assertTrue(predicates.getAllValues().getLast().test(entry));
    assertThrows(
        DomainException.class,
        () ->
            fixture.service.issue(
                fixture.identity, USER, LOGIN_SESSION, VIEW, 8L, encode(SECOND_SUBJECT_KEY)));
    verify(fixture.registry, times(1)).upsert(eq(ENV), eq(INSTANCE), any(), any());
  }

  private static Grant grant(byte[] subjectKey, long epoch) {
    return Grant.newBuilder()
        .setKey(
            GrantKey.newBuilder()
                .setSubjectKey(ByteString.copyFrom(subjectKey))
                .setStreamType("ide-data")
                .setReference(VIEW.toString()))
        .setBindingEpoch(epoch)
        .build();
  }

  private static UUID holderId(UUID viewId) {
    return UUID.nameUUIDFromBytes((ENV + ":" + viewId).getBytes(StandardCharsets.UTF_8));
  }

  private static byte[] key(int value) {
    byte[] key = new byte[32];
    Arrays.fill(key, (byte) value);
    return key;
  }

  private static String encode(byte[] bytes) {
    return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
  }

  private static final class Fixture {
    private final DaemonConnectionIdentity identity = new DaemonConnectionIdentity(ENV, INSTANCE);
    private final EnvironmentService environmentService = mock(EnvironmentService.class);
    private final DaemonGrantRegistry registry = mock(DaemonGrantRegistry.class);
    private final EnvironmentDaemonServer server = mock(EnvironmentDaemonServer.class);
    private final SystemSettingsSnapshot settings = mock(SystemSettingsSnapshot.class);
    private final SystemSettings systemSettings = mock(SystemSettings.class);
    private final AtomicReference<DaemonGrantRegistry.Owner> upsertedOwner =
        new AtomicReference<>();
    private final AtomicReference<Grant> upsertedGrant = new AtomicReference<>();
    private final IdeDataGrantService service;

    private Fixture(List<String> stunUrls) {
      when(server.grantRegistry()).thenReturn(registry);
      when(registry.entries(ENV, INSTANCE)).thenReturn(List.of());
      when(environmentService.findReadyRoute(ENV))
          .thenReturn(
              Optional.of(new EnvironmentReadyRoute(UUID.fromString(INSTANCE), DAEMON_KEY)));
      when(settings.get()).thenReturn(systemSettings);
      when(systemSettings.mux()).thenReturn(new SystemSettings.Mux(stunUrls, 0));
      when(registry.upsert(eq(ENV), eq(INSTANCE), any(), any()))
          .thenAnswer(
              invocation -> {
                upsertedOwner.set(invocation.getArgument(2));
                upsertedGrant.set(invocation.getArgument(3));
                return CompletableFuture.completedFuture(null);
              });
      service = new IdeDataGrantService(environmentService, server, settings);
    }

    private void serverReadyIdentity() {
      when(server.readyConnectionIdentities()).thenReturn(List.of(identity));
    }
  }
}
