package fun.fengwk.kkstudio.harness.runtime;

import static fun.fengwk.kkstudio.harness.runtime.HarnessRuntimeTestSupport.T0;
import static fun.fengwk.kkstudio.harness.runtime.HarnessRuntimeTestSupport.seedBaseline;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds.id;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds.key;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.common.error.DomainErrorCode;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.api.thread.StopCommand;
import fun.fengwk.kkstudio.harness.api.thread.ThreadExecutionControl;
import fun.fengwk.kkstudio.harness.api.thread.ThreadKind;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.runtime.store.testing.InMemoryHarnessStore;

import java.util.List;
import java.util.UUID;

/** 执行树收集：目标子树、派生停止身份、直接父锁集合与规范排序。 */
class StopTreeCollectorTest {

  private InMemoryHarnessStore store;

  @BeforeEach
  void setUp() {
    store = new InMemoryHarnessStore();
  }

  @Test
  void collectsSubtreeAndDirectParentLocksWithoutUnrelatedSiblings() {
    HarnessRuntimeTestSupport.Baseline root = seedBaseline(store);
    Long child =
        insertChild(root.threadId(), root.threadId(), root.sessionId(), root.rootEntryId());
    Long grandChild = insertChild(child, root.threadId(), root.sessionId(), root.rootEntryId());
    Long firstLeaf = insertChild(grandChild, root.threadId(), root.sessionId(), root.rootEntryId());
    Long sibling = insertChild(child, root.threadId(), root.sessionId(), root.rootEntryId());
    Long secondLeaf = insertChild(sibling, root.threadId(), root.sessionId(), root.rootEntryId());
    Long unrelatedSibling =
        insertChild(root.threadId(), root.threadId(), root.sessionId(), root.rootEntryId());
    UUID stopRequestId = key(41L);

    StopTreeCollector.Tree tree =
        store.transaction(
            tx -> StopTreeCollector.collect(tx, new StopCommand(child, stopRequestId, 0L)));

    assertEquals(
        List.of(child, grandChild, sibling, firstLeaf, secondLeaf),
        tree.candidates().stream().map(candidate -> candidate.thread().id()).toList());
    assertEquals(stopRequestId, candidate(tree, child).stopRequestId());
    assertEquals(
        StopTreeCollector.deriveChildStopRequestId(stopRequestId, grandChild),
        candidate(tree, grandChild).stopRequestId());
    UUID siblingRequest = StopTreeCollector.deriveChildStopRequestId(stopRequestId, sibling);
    assertEquals(siblingRequest, candidate(tree, sibling).stopRequestId());
    assertEquals(
        StopTreeCollector.deriveChildStopRequestId(
            candidate(tree, grandChild).stopRequestId(), firstLeaf),
        candidate(tree, firstLeaf).stopRequestId());
    assertEquals(
        StopTreeCollector.deriveChildStopRequestId(siblingRequest, secondLeaf),
        candidate(tree, secondLeaf).stopRequestId());
    assertEquals(List.of(root.sessionId()), tree.sessionIds());
    assertEquals(
        List.of(root.threadId(), child, grandChild, sibling, firstLeaf, secondLeaf).stream()
            .sorted()
            .toList(),
        tree.threadIds());
    assertFalse(tree.threadIds().contains(unrelatedSibling));
  }

  @Test
  void crossSessionLocksIncludeOnlySubtreeAndImmediateParent() {
    var root = seedBaseline(store);
    var parent = insertSubagent(root.threadId(), root.threadId());
    var target = insertSubagent(parent.threadId(), root.threadId());
    var child = insertSubagent(target.threadId(), root.threadId());
    insertSubagent(parent.threadId(), root.threadId()); // 目标的兄弟不参与停止或交付

    var tree =
        store.transaction(
            tx -> {
              tx.threads().lockTree(root.threadId());
              return StopTreeCollector.collect(
                  tx, new StopCommand(target.threadId(), key(47L), 0L));
            });

    assertEquals(
        List.of(target.threadId(), child.threadId()),
        tree.candidates().stream().map(candidate -> candidate.thread().id()).toList());
    assertEquals(List.of(parent.threadId(), target.threadId(), child.threadId()), tree.threadIds());
    assertEquals(
        List.of(parent.sessionId(), target.sessionId(), child.sessionId()), tree.sessionIds());
  }

  @Test
  void rootTargetDoesNotAddAParentLock() {
    HarnessRuntimeTestSupport.Baseline root = seedBaseline(store);

    StopTreeCollector.Tree tree =
        store.transaction(
            tx -> StopTreeCollector.collect(tx, new StopCommand(root.threadId(), key(42L), 0L)));

    assertEquals(1, tree.candidates().size());
    assertEquals(List.of(root.sessionId()), tree.sessionIds());
    assertEquals(List.of(root.threadId()), tree.threadIds());
  }

  @Test
  void missingTargetIsNotFoundBeforeAnyCollection() {
    DomainException error =
        assertThrows(
            DomainException.class,
            () ->
                store.transaction(
                    tx -> StopTreeCollector.collect(tx, new StopCommand(id(99L), key(43L), 0L))));

    assertEquals(DomainErrorCode.NOT_FOUND, error.code());
    assertEquals("thread", error.resource());
    assertTrue(error.getMessage().contains(id(99L).toString()));
  }

  @Test
  void childStopRequestIdIsDeterministicAndRejectsMissingInputs() {
    UUID parentStopRequestId = key(44L);
    Long childThreadId = id(45L);

    assertEquals(
        StopTreeCollector.deriveChildStopRequestId(parentStopRequestId, childThreadId),
        StopTreeCollector.deriveChildStopRequestId(parentStopRequestId, childThreadId));
    assertNotEquals(
        StopTreeCollector.deriveChildStopRequestId(parentStopRequestId, childThreadId),
        StopTreeCollector.deriveChildStopRequestId(parentStopRequestId, id(46L)));
    assertThrows(
        NullPointerException.class,
        () -> StopTreeCollector.deriveChildStopRequestId(null, childThreadId));
    assertThrows(
        NullPointerException.class,
        () -> StopTreeCollector.deriveChildStopRequestId(parentStopRequestId, null));
  }

  private static StopTreeCollector.Candidate candidate(StopTreeCollector.Tree tree, Long threadId) {
    return tree.candidates().stream()
        .filter(candidate -> candidate.thread().id().equals(threadId))
        .findFirst()
        .orElseThrow();
  }

  private HarnessRuntimeTestSupport.Baseline insertSubagent(Long parentId, Long rootId) {
    Long sessionId = store.nextId();
    Long headId = store.nextId();
    store.transaction(
        tx -> {
          tx.sessions().insert(HarnessRuntimeTestSupport.session(sessionId));
          tx.entries().insert(HarnessRuntimeTestSupport.rootEntry(headId, sessionId));
          return null;
        });
    Long threadId = insertChild(parentId, rootId, sessionId, headId);
    return new HarnessRuntimeTestSupport.Baseline(sessionId, headId, threadId);
  }

  private Long insertChild(
      Long parentThreadId, Long rootThreadId, Long sessionId, Long headEntryId) {
    Long childId = store.nextId();
    store.transaction(
        tx -> {
          tx.threads()
              .insert(
                  new ThreadState(
                      childId,
                      sessionId,
                      parentThreadId,
                      headEntryId,
                      null,
                      "child-branch",
                      rootThreadId,
                      null,
                      ThreadKind.SUBAGENT,
                      null,
                      ThreadExecutionControl.RUNNABLE,
                      0L,
                      1L,
                      0L,
                      T0,
                      T0));
          return null;
        });
    return childId;
  }
}
