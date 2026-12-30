package fun.fengwk.kkstudio.harness.runtime;

import static fun.fengwk.kkstudio.harness.runtime.HarnessRuntimeTestSupport.T0;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.common.error.DomainErrorCode;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.api.RenameSessionCommand;
import fun.fengwk.kkstudio.harness.api.session.Session;
import fun.fengwk.kkstudio.harness.runtime.store.testing.InMemoryHarnessStore;
import fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds;
import fun.fengwk.kkstudio.harness.spi.AcceptancePreflight;

import java.time.Clock;
import java.time.ZoneOffset;

/** renameSession / getSession 的直接控制面语义（InMemory 之上）。 */
class HarnessRenameTest {

  private InMemoryHarnessStore store;
  private HarnessRuntime runtime;

  @BeforeEach
  void setUp() {
    store = new InMemoryHarnessStore();
    runtime = HarnessRuntimeTestSupport.runtime(store, Clock.fixed(T0, ZoneOffset.UTC));
  }

  private Session newSession(Long sessionId, Long threadId) {
    runtime.createSession(
        sessionId,
        threadId,
        "hello",
        HarnessRuntimeTestSupport.settings(),
        null,
        ignored -> {},
        AcceptancePreflight.IDENTITY);
    return store.transaction(tx -> tx.sessions().find(sessionId).orElseThrow());
  }

  @Test
  void renameBranchChecksOriginalAndSiblingNamesUnderLock() {
    var seed = HarnessRuntimeTestSupport.seedContinuationChain(store, true);
    Long id = TestIds.id(900);
    HarnessRuntimeTestSupport.createBranch(
        runtime,
        seed.threadId(),
        seed.turnEndEntryId(),
        id,
        "branch",
        HarnessRuntimeTestSupport.branchOpeningTurn(id));
    var before = runtime.findThreadState(id).orElseThrow();
    var session = before.sessionId();
    String sibling = runtime.findThreadState(seed.threadId()).orElseThrow().name();
    assertEquals(
        "THREAD_NAME_CONFLICT",
        assertThrows(
                DomainException.class, () -> runtime.renameBranch(session, id, sibling, "branch"))
            .reason());
    assertTrue(runtime.renameBranch(session, id, " new  label ", "branch"));
    assertFalse(runtime.renameBranch(session, id, "new label", "new label"));
    assertThrows(DomainException.class, () -> runtime.renameBranch(session, id, "lost", "branch"));
    var after = runtime.findThreadState(id).orElseThrow();
    assertEquals("new label", after.name());
    assertEquals(before.version() + 1, after.version());
    assertEquals(before.renameBranch("new label", after.updatedAt()), after);
  }

  @Test
  void renameSessionReplacesNameAndKeepsIdentityAndGetSessionSeesIt() {
    // 直接控制面：重命名只替换 name；createdAt 与 id 不变；getSession 返回当前投影。
    Long sessionId = TestIds.id(101);
    Long threadId = TestIds.id(102);
    Session created = newSession(sessionId, threadId);
    Session renamed = runtime.renameSession(new RenameSessionCommand(sessionId, "  new  name  "));
    assertEquals("new name", renamed.name());
    assertEquals(created.id(), renamed.id());
    assertEquals(created.createdAt(), renamed.createdAt());
    assertEquals(renamed, store.transaction(tx -> tx.sessions().find(sessionId).orElseThrow()));
    // Thread 名不受 Session rename 影响。
    assertEquals("main", runtime.listThreadsBySession(sessionId).getFirst().name());
  }

  @Test
  void renameSessionSameNormalizedNameIsNoOp() {
    // 同名（规范化后相同）重命名必须 no-op：不改变任何字段（version-less Session 按对象全等判断）。
    Long sessionId = TestIds.id(103);
    Session current = newSession(sessionId, TestIds.id(104));
    Session again = runtime.renameSession(new RenameSessionCommand(sessionId, " hello "));
    assertEquals(current, again);
  }

  @Test
  void renameSessionMissingSessionThrowsNotFound() {
    // 重命名不存在的 Session 抛 NotFound，不落任何行。
    DomainException rename =
        assertThrows(
            DomainException.class,
            () -> runtime.renameSession(new RenameSessionCommand(TestIds.id(999), "x")));
    assertEquals(DomainErrorCode.NOT_FOUND, rename.code());
    assertEquals("session", rename.resource());
  }

  @Test
  void renameCommandsNormalizeButRejectBlankAndOverlongNames() {
    // 命令构造即规范化：空白拒绝；超过 256 码点抛 IllegalArgumentException（绝不截断）。
    assertThrows(
        IllegalArgumentException.class, () -> new RenameSessionCommand(TestIds.id(1), "   "));
    RenameSessionCommand padded = new RenameSessionCommand(TestIds.id(1), " a\t b ");
    assertEquals("a b", padded.name());
    String overLong = "长".repeat(300);
    assertThrows(
        IllegalArgumentException.class, () -> new RenameSessionCommand(TestIds.id(1), overLong));
    // 恰好 256 码点可接受（与 Session/Thread 构造器同一共享工具）。
    String exactly256 = "长".repeat(256);
    assertEquals(exactly256, new RenameSessionCommand(TestIds.id(1), exactly256).name());
  }
}
