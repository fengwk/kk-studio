package fun.fengwk.kkstudio.platform.harness.local;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.api.entry.TurnStartReason;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.EntryPath;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.thread.ThreadRuntimeStatus;
import fun.fengwk.kkstudio.harness.api.thread.ThreadSnapshot;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.local.LocalTurnWorker;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.harness.spi.work.WorkTarget;
import fun.fengwk.kkstudio.platform.harness.store.LocalTurnStoreTestSupport;
import fun.fengwk.kkstudio.platformtest.harness.HarnessRuntimeTestFixtures;

import java.util.List;
import java.util.UUID;

/** Capability display reads the binding preparation while the first Local run is still open. */
class LocalRuntimeCapabilityProjectionTest {

  @Test
  void projectsAdmissionCapabilitiesForAnOpenFirstRun() {
    HarnessStore store = LocalTurnStoreTestSupport.resetStore();
    EnvironmentId environment = EnvironmentId.of(UUID.randomUUID());
    LocalTurnStoreTestSupport.seedEnvironment(environment.value());
    var seed = LocalTurnStoreTestSupport.seedLocalTurn(store, environment, UUID.randomUUID());
    LocalRuntimeCapabilityProjection projection = new LocalRuntimeCapabilityProjection(store);

    var capabilities = projection.project(snapshot(seed.threadId(), "local", null));

    assertNotNull(capabilities);
    assertEquals("claude", capabilities.runtime());
    assertEquals("test", capabilities.version());
    assertTrue(capabilities.compact());
    assertFalse(capabilities.nativeAgent());
    assertFalse(capabilities.answer());
    assertFalse(capabilities.steer());
  }

  @Test
  void keepsBindingCapabilitiesAfterTheCompletedExecutionRowIsDeleted() {
    HarnessStore store = LocalTurnStoreTestSupport.resetStore();
    EnvironmentId environment = EnvironmentId.of(UUID.randomUUID());
    LocalTurnStoreTestSupport.seedEnvironment(environment.value());
    UUID runId = UUID.randomUUID();
    var seed = LocalTurnStoreTestSupport.seedLocalTurn(store, environment, runId);
    store.transaction(
        tx -> {
          tx.threads().lock(seed.threadId()).orElseThrow();
          var local = LocalTurnStoreTestSupport.privateStore(tx);
          local.lock(runId).orElseThrow();
          local.end(runId, seed.input(), "SUCCEEDED");
          tx.work().delete(new WorkTarget(LocalTurnWorker.TYPE, runId));
          local.delete(runId);
          return null;
        });
    LocalRuntimeCapabilityProjection projection = new LocalRuntimeCapabilityProjection(store);

    var capabilities = projection.project(snapshot(seed.threadId(), "local", null));

    assertNotNull(capabilities);
    assertEquals("claude", capabilities.runtime());
    assertEquals("test", capabilities.version());
    assertTrue(capabilities.compact());
    assertFalse(capabilities.nativeAgent());
    assertFalse(capabilities.answer());
    assertFalse(capabilities.steer());
  }

  /**
   * A retained Local binding must not present a Thread that now runs on another Driver as Local.
   */
  @Test
  void hidesRetainedBindingUnlessTheCurrentDriverIsLocal() {
    HarnessStore store = LocalTurnStoreTestSupport.resetStore();
    EnvironmentId environment = EnvironmentId.of(UUID.randomUUID());
    LocalTurnStoreTestSupport.seedEnvironment(environment.value());
    var seed = LocalTurnStoreTestSupport.seedLocalTurn(store, environment, UUID.randomUUID());
    LocalRuntimeCapabilityProjection projection = new LocalRuntimeCapabilityProjection(store);

    assertNull(projection.project(HarnessRuntimeTestFixtures.idleSnapshot(seed.threadId())));
    assertNull(projection.project(snapshot(seed.threadId(), "builtin", null)));
    assertNull(projection.project(snapshot(seed.threadId(), "local", identity("builtin"))));
    assertNotNull(projection.project(snapshot(seed.threadId(), "builtin", identity("local"))));
  }

  private static ThreadSnapshot snapshot(UUID threadId, String driver, TurnIdentity active) {
    Entry root = HarnessRuntimeTestFixtures.rootEntry();
    Entry start =
        new Entry(
            HarnessRuntimeTestFixtures.id(2),
            root.sessionId(),
            root.id(),
            new TurnStartPayload(
                TurnStartReason.INPUT,
                HarnessRuntimeTestFixtures.settings(),
                threadId,
                null,
                identity(driver)),
            HarnessRuntimeTestFixtures.NOW);
    return HarnessRuntimeTestFixtures.snapshot(
        HarnessRuntimeTestFixtures.activeThread(threadId, start.id()),
        new EntryPath(List.of(root, start)),
        List.of(),
        null,
        List.of(),
        List.of(),
        List.of(),
        ThreadRuntimeStatus.RUNNING,
        active,
        List.of());
  }

  private static TurnIdentity identity(String driver) {
    return new TurnIdentity(
        UUID.randomUUID(),
        UUID.randomUUID(),
        new UUID(0L, 999L),
        new TurnIdentity.AgentRef(
            HarnessRuntimeTestFixtures.DEFAULT_AGENT_ID, UUID.randomUUID(), driver),
        null,
        List.of(),
        HarnessRuntimeTestFixtures.id(1),
        1L);
  }
}
