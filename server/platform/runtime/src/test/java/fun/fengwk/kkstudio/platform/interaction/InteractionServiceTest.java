package fun.fengwk.kkstudio.platform.interaction;

import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.transaction.PlatformTransactionManager;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.api.ToolApprovalCommand;
import fun.fengwk.kkstudio.harness.api.ToolInputAcceptance;
import fun.fengwk.kkstudio.harness.api.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.TurnToolApprovalCommand;
import fun.fengwk.kkstudio.harness.api.TurnToolInputSubmissionCommand;
import fun.fengwk.kkstudio.harness.api.tool.ToolApprovalDecision;
import fun.fengwk.kkstudio.harness.api.tool.ToolInvocation;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.account.StudioRole;
import fun.fengwk.kkstudio.platform.orchestration.HarnessTurnAuthorization;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** 人工交互写入必须先锁 Chat Space 回合授权，再调用 turn-scoped Runtime API。 */
class InteractionServiceTest {

  private static UUID id(long value) {
    return new UUID(0L, value);
  }

  private static final StudioPrincipal PRINCIPAL =
      new StudioPrincipal(id(1), "alice", StudioRole.USER);

  private ObjectProvider<HarnessRuntime> runtimes;
  private HarnessRuntime runtime;
  private HarnessTurnAuthorization authorization;
  private InteractionService service;
  private TurnIdentity identity;

  @BeforeEach
  @SuppressWarnings("unchecked")
  void setUp() {
    runtimes = mock(ObjectProvider.class);
    runtime = mock(HarnessRuntime.class);
    authorization = mock(HarnessTurnAuthorization.class);
    when(runtimes.getIfAvailable()).thenReturn(runtime);
    when(runtime.findRootThreadId(any()))
        .thenAnswer(invocation -> Optional.of(invocation.getArgument(0)));
    identity = mock(TurnIdentity.class);
    when(identity.turnId()).thenReturn(id(103));
    when(runtime.findActiveTurn(id(100))).thenReturn(Optional.of(identity));
    service =
        new InteractionService(runtimes, authorization, mock(PlatformTransactionManager.class));
  }

  /** The HTTP answer preserves its question ID and actor while Runtime enforces its owning turn. */
  @Test
  void submitsTurnScopedInputAfterAuthorization() {
    TurnToolInputSubmissionCommand command =
        new TurnToolInputSubmissionCommand(
            id(100), id(1), id(103), id(101), id(102), "spoofed", false, List.of(List.of("ans")));
    ToolInputAcceptance expected = mock(ToolInputAcceptance.class);
    TurnToolInputSubmissionCommand authenticated =
        new TurnToolInputSubmissionCommand(
            id(100),
            id(1),
            id(103),
            id(101),
            id(102),
            PRINCIPAL.userId().toString(),
            false,
            List.of(List.of("ans")));
    when(runtime.submitTurnToolInput(authenticated)).thenReturn(expected);

    assertSame(expected, service.submitInput(PRINCIPAL, command));

    verify(authorization).lockActive(PRINCIPAL.userId(), id(100), identity);
    verify(runtime).submitTurnToolInput(authenticated);
    verify(runtime, never()).submitTurnToolInput(any());
  }

  /** Approval decisions use the turn-scoped runtime control after Chat Space authorization. */
  @Test
  void decidesTurnScopedApproval() {
    ToolApprovalCommand approval =
        new ToolApprovalCommand(
            id(100), id(101), ToolApprovalDecision.DENIED, id(102), "spoofed", "rejected");
    TurnToolApprovalCommand command = new TurnToolApprovalCommand(id(1), id(103), approval);
    ToolInvocation expected = mock(ToolInvocation.class);
    ToolApprovalCommand authenticated =
        new ToolApprovalCommand(
            id(100),
            id(101),
            ToolApprovalDecision.DENIED,
            id(102),
            PRINCIPAL.userId().toString(),
            "rejected");
    when(runtime.decideTurnToolApproval(new TurnToolApprovalCommand(id(1), id(103), authenticated)))
        .thenReturn(expected);

    assertSame(expected, service.decideApproval(PRINCIPAL, command));

    verify(authorization).lockActive(PRINCIPAL.userId(), id(100), identity);
    verify(runtime)
        .decideTurnToolApproval(new TurnToolApprovalCommand(id(1), id(103), authenticated));
    verify(runtime, never()).decideTurnToolApproval(any());
  }

  /** Missing resources fail before acquiring authorization locks or invoking the Runtime write. */
  @Test
  void missingThreadFailsBeforeWrites() {
    UUID threadId = id(999);
    when(runtime.findRootThreadId(threadId)).thenReturn(Optional.empty());
    TurnToolInputSubmissionCommand submit =
        new TurnToolInputSubmissionCommand(
            threadId, id(1), id(103), id(101), id(102), "alice", true, List.of());

    assertThrows(DomainException.class, () -> service.submitInput(PRINCIPAL, submit));

    verify(authorization, never()).lockActive(any(), any(), any());
    verify(runtime, never()).submitTurnToolInput(any());
  }
}
