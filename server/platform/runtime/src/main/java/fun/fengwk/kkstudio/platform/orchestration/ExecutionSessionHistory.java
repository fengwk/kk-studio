package fun.fengwk.kkstudio.platform.orchestration;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.EntryPath;
import fun.fengwk.kkstudio.harness.api.thread.ThreadKind;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.platform.harness.access.ExecutionLookup.Execution;
import fun.fengwk.kkstudio.platform.harness.access.SpaceAccess;
import fun.fengwk.kkstudio.platform.harness.access.SpaceRelations.ItemKind;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** Reads user-visible Thread paths within the execution's visible Chat Space. */
@Component
class ExecutionSessionHistory {
  private final ObjectProvider<HarnessRuntime> runtimes;
  private final SpaceAccess access;

  ExecutionSessionHistory(ObjectProvider<HarnessRuntime> runtimes, SpaceAccess access) {
    this.runtimes = runtimes;
    this.access = access;
  }

  ThreadState requireVisibleThread(Execution execution, UUID threadId) {
    ThreadState thread = runtimes.getObject().findThreadState(threadId).orElse(null);
    if (thread == null || thread.kind() != ThreadKind.USER) {
      return null;
    }
    var placement =
        access.visiblePlacement(execution.actor(), ItemKind.SESSION, thread.sessionId());
    if (placement.isEmpty() || !placement.get().spaceId().equals(execution.space())) {
      return null;
    }
    return thread;
  }

  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  EntryPath currentPath(Execution execution, UUID threadId) {
    ThreadState thread = requireVisibleThread(execution, threadId);
    if (thread == null) {
      return null;
    }
    return runtimes.getObject().getThreadHistory(threadId).path();
  }

  /**
   * Captures user Thread heads first, then resolves each immutable prefix through that head. Later
   * appends cannot enter the export, even if the Thread advances while the other paths are read.
   */
  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  List<FixedThreadHistory> fixedSessionHistories(Execution execution, UUID sessionId) {
    var placement = access.visiblePlacement(execution.actor(), ItemKind.SESSION, sessionId);
    if (placement.isEmpty() || !placement.get().spaceId().equals(execution.space())) {
      return null;
    }
    var runtime = runtimes.getObject();
    List<ThreadState> heads =
        runtime.listThreadsBySession(sessionId).stream()
            .filter(thread -> thread.kind() == ThreadKind.USER)
            .toList();
    List<FixedThreadHistory> result = new ArrayList<>(heads.size());
    for (ThreadState head : heads) {
      EntryPath current = runtime.getThreadHistory(head.id()).path();
      result.add(new FixedThreadHistory(head, prefixAtHead(current.entries(), head.headEntryId())));
    }
    return List.copyOf(result);
  }

  static List<Entry> prefixAtHead(List<Entry> currentPath, UUID fixedHeadId) {
    int headIndex = -1;
    for (int i = 0; i < currentPath.size(); i++) {
      if (currentPath.get(i).id().equals(fixedHeadId)) {
        headIndex = i;
        break;
      }
    }
    if (headIndex < 0) {
      throw new IllegalStateException("Captured Thread head is not on its current history path");
    }
    return List.copyOf(currentPath.subList(0, headIndex + 1));
  }

  record FixedThreadHistory(ThreadState thread, List<Entry> entries) {
    FixedThreadHistory {
      entries = List.copyOf(entries);
    }
  }

  static UUID parseCanonicalUuid(String value) {
    try {
      UUID id = UUID.fromString(value);
      return id.toString().equals(value) ? id : null;
    } catch (IllegalArgumentException invalid) {
      return null;
    }
  }
}
