package fun.fengwk.kkstudio.web.runtime;

import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.api.ActiveExecution;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.platform.harness.access.ExecutionLookup.Execution;
import fun.fengwk.kkstudio.platform.harness.access.HarnessExecutionLookup;
import fun.fengwk.kkstudio.platform.harness.store.HarnessAccountEligibility;

import java.util.Optional;
import java.util.UUID;

class ShellJobAuthorizationTest {
  @Test
  void authorizationRequiresTheOwningThreadsSessionAndRootNotTheTurnId() {
    var tx = mock(HarnessStore.Transaction.class);
    var thread = mock(ThreadState.class);
    var identity = mock(TurnIdentity.class);
    var accounts = mock(HarnessAccountEligibility.class);
    var authorization = mock(HarnessExecutionLookup.class);
    UUID session = UUID.randomUUID();
    UUID root = UUID.randomUUID();
    UUID turn = UUID.randomUUID();
    UUID environment = UUID.randomUUID();
    when(thread.sessionId()).thenReturn(session);
    when(thread.rootThreadId()).thenReturn(root);
    when(identity.turnId()).thenReturn(turn);
    when(identity.placement())
        .thenReturn(new TurnIdentity.Placement(environment, new UUID(0L, 998L), "/tmp"));
    when(authorization.authorize(any()))
        .thenAnswer(
            invocation -> {
              ActiveExecution active = invocation.getArgument(0);
              return session.equals(active.sessionId()) && root.equals(active.rootThreadId())
                  ? Optional.of(mock(Execution.class))
                  : Optional.empty();
            });
    assertNotEquals(root, turn);
    assertTrue(
        HarnessRuntimeConfiguration.shellJobEligibility(authorization, accounts)
            .test(tx, thread, identity));
    verifyNoInteractions(tx);
  }
}
