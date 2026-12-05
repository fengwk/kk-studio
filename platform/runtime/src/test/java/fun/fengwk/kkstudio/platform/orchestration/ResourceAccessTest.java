package fun.fengwk.kkstudio.platform.orchestration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.dao.DataAccessResourceFailureException;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.api.thread.ThreadKind;
import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.account.StudioRole;
import fun.fengwk.kkstudio.platform.account.StudioUserLock;
import fun.fengwk.kkstudio.platform.harness.store.HarnessPlacementQuery;
import fun.fengwk.kkstudio.platform.harness.store.HarnessPlacementQuery.ThreadRoot;
import fun.fengwk.kkstudio.platform.orchestration.ResourceOwnership.Kind;
import fun.fengwk.kkstudio.platform.orchestration.ResourceOwnership.Placement;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

class ResourceAccessTest {
  private static final UUID ACTOR_ID = new UUID(0, 1);
  private static final StudioPrincipal ACTOR =
      new StudioPrincipal(ACTOR_ID, "user", StudioRole.USER);
  private static final StudioPrincipal ADMIN =
      new StudioPrincipal(ACTOR_ID, "admin", StudioRole.ADMIN);
  private static final UUID WORKSPACE = new UUID(0, 2);
  private static final UUID SESSION = new UUID(0, 3);
  private static final UUID ROOT = new UUID(0, 4);
  private static final UUID CHILD = new UUID(0, 5);
  private static final Placement MEMBER = new Placement(WORKSPACE, "workspace", true);
  private static final Placement NON_MEMBER = new Placement(WORKSPACE, "workspace", false);

  private ObjectProvider<ResourceOwnership> port;
  private ResourceOwnership ownership;
  private HarnessPlacementQuery harness;
  private StudioUserLock users;
  private ResourceAccess access;

  @BeforeEach
  @SuppressWarnings("unchecked")
  void setUp() {
    port = mock(ObjectProvider.class);
    ownership = mock(ResourceOwnership.class);
    harness = mock(HarnessPlacementQuery.class);
    users = mock(StudioUserLock.class);
    when(port.getIfAvailable()).thenReturn(ownership);
    access = new ResourceAccess(port, harness, users);
  }

  /** A registered resource never grants access by role or by its actorless scope. */
  @Test
  void placementIsNotAuthorization() {
    UUID canvas = UUID.randomUUID();
    when(ownership.findPlacements(Kind.CANVAS, List.of(canvas), null))
        .thenReturn(Map.of(canvas, NON_MEMBER));
    when(ownership.findPlacements(Kind.CANVAS, List.of(canvas), ACTOR_ID))
        .thenReturn(Map.of(canvas, MEMBER));
    assertEquals(Optional.of(NON_MEMBER), access.placement(Kind.CANVAS, canvas));
    assertTrue(access.allows(ACTOR, Kind.CANVAS, canvas));
    when(ownership.findPlacements(Kind.CANVAS, List.of(canvas), ACTOR_ID))
        .thenReturn(Map.of(canvas, NON_MEMBER));
    assertFalse(access.allows(ACTOR, Kind.CANVAS, canvas));
    denied(() -> access.require(ADMIN, Kind.CANVAS, canvas));
  }

  /** An unplaced private prompt-task Session is not exposed to administrators. */
  @Test
  void standalonePluginPromptTasksAreNotVisibleToAdministrators() {
    denied(() -> access.require(ADMIN, Kind.SESSION, SESSION));
    when(harness.isPluginTaskSession(SESSION)).thenReturn(true);
    assertFalse(access.allows(ADMIN, Kind.SESSION, SESSION));
    assertFalse(access.allows(ACTOR, Kind.SESSION, SESSION));
    assertFalse(access.allows(ADMIN, Kind.CANVAS, SESSION));
    when(harness.threadRoots(List.of(ROOT)))
        .thenReturn(List.of(new ThreadRoot(ROOT, ROOT, SESSION, ThreadKind.PLUGIN_TASK)));
    assertFalse(access.allowsThread(ADMIN, ROOT));
    denied(() -> access.requireThread(ADMIN, ROOT));
  }

  /** Missing infrastructure is not evidence of an unplaced plugin Session. */
  @Test
  void missingOwnershipAndFailuresDoNotGrantPluginException() {
    when(port.getIfAvailable()).thenReturn(null);
    denied(() -> access.require(ADMIN, Kind.SESSION, SESSION));
    denied(() -> access.requireThread(ADMIN, ROOT));
    verifyNoInteractions(harness);

    when(port.getIfAvailable()).thenReturn(ownership);
    var failure = new DataAccessResourceFailureException("database unavailable");
    when(ownership.findPlacements(Kind.SESSION, List.of(SESSION), ACTOR_ID)).thenThrow(failure);
    assertSame(
        failure,
        assertThrows(
            DataAccessResourceFailureException.class,
            () -> access.allows(ADMIN, Kind.SESSION, SESSION)));
  }

  /** Thread authorization follows its canonical root, never a guessed Session or missing target. */
  @Test
  void threadAccessRequiresDurableTargetAndRoot() {
    when(harness.threadRoots(List.of(CHILD)))
        .thenReturn(List.of(new ThreadRoot(CHILD, ROOT, SESSION, ThreadKind.USER)));
    assertEquals(Optional.of(SESSION), access.rootSession(CHILD));
    assertFalse(access.allowsThread(ADMIN, CHILD));
    when(ownership.findPlacements(Kind.SESSION, List.of(SESSION), ACTOR_ID))
        .thenReturn(Map.of(SESSION, MEMBER));
    assertTrue(access.allowsThread(ACTOR, CHILD));
    denied(() -> access.requireThread(ADMIN, ROOT));
  }

  @Test
  void pluginPromptTaskThreadsAndActionsArePrivateFromAdministrators() {
    when(harness.threadRoots(List.of(ROOT)))
        .thenReturn(List.of(new ThreadRoot(ROOT, ROOT, SESSION, ThreadKind.PLUGIN_TASK)));
    when(harness.threadRoots(List.of(CHILD)))
        .thenReturn(List.of(new ThreadRoot(CHILD, ROOT, SESSION, ThreadKind.PLUGIN_TASK)));
    assertFalse(access.allowsThread(ADMIN, CHILD));
    assertFalse(access.allowsThread(ACTOR, CHILD));
    assertFalse(access.allowInteractionRoot(ADMIN, ROOT));
    denied(() -> access.requireThread(ADMIN, CHILD));
    when(users.shareAccess(ACTOR_ID)).thenReturn(new StudioUserLock.Access(StudioRole.ADMIN, true));
    denied(() -> access.lockThread(ADMIN, CHILD));
  }

  /** A racing removal can win after the initial lookup; only the member lock admits the write. */
  @Test
  void threadWriteLocksAccountFirstAndRequiresMemberShareLock() {
    when(users.shareAccess(ACTOR_ID)).thenReturn(new StudioUserLock.Access(StudioRole.ADMIN, true));
    when(harness.threadRoots(List.of(CHILD)))
        .thenReturn(List.of(new ThreadRoot(CHILD, ROOT, SESSION, ThreadKind.USER)));
    when(ownership.findPlacements(Kind.SESSION, List.of(SESSION), ACTOR_ID))
        .thenReturn(Map.of(SESSION, MEMBER));
    when(ownership.lockMember(WORKSPACE, ACTOR_ID)).thenReturn(true, false);
    access.lockThread(ADMIN, CHILD);
    var ordered = inOrder(users, harness, ownership);
    ordered.verify(users).shareAccess(ACTOR_ID);
    ordered.verify(harness).threadRoots(List.of(CHILD));
    ordered.verify(ownership).findPlacements(Kind.SESSION, List.of(SESSION), ACTOR_ID);
    ordered.verify(ownership).lockMember(WORKSPACE, ACTOR_ID);
    denied(() -> access.lockThread(ADMIN, CHILD));
  }

  /** Write admission uses the locked, enabled account rather than the principal's cached role. */
  @Test
  void pluginWritesUseCurrentAccountRoleAndEnabledStatus() {
    when(users.shareAccess(ACTOR_ID))
        .thenReturn(new StudioUserLock.Access(StudioRole.ADMIN, false));
    denied(() -> access.lockThread(ADMIN, ROOT));
    denied(() -> access.lock(ADMIN, Kind.SESSION, SESSION));
    verifyNoInteractions(harness, ownership);

    when(users.shareAccess(ACTOR_ID)).thenReturn(new StudioUserLock.Access(StudioRole.USER, true));
    denied(() -> access.lock(ADMIN, Kind.SESSION, SESSION));
    when(users.shareAccess(ACTOR_ID)).thenReturn(new StudioUserLock.Access(StudioRole.ADMIN, true));
    when(ownership.findPlacements(Kind.SESSION, List.of(SESSION), ACTOR_ID))
        .thenReturn(Map.of(SESSION, MEMBER));
    when(ownership.lockMember(WORKSPACE, ACTOR_ID)).thenReturn(true);
    access.lock(ACTOR, Kind.SESSION, SESSION);
  }

  private static void denied(Runnable attempt) {
    assertEquals("RESOURCE_NOT_FOUND", assertThrows(DomainException.class, attempt::run).reason());
  }
}
