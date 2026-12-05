package fun.fengwk.kkstudio.web.controller;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.platform.account.StudioBrowserSession;
import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.account.StudioPrincipalArgumentResolver;
import fun.fengwk.kkstudio.platform.account.StudioRole;
import fun.fengwk.kkstudio.platform.harness.http.HarnessTurnController;
import fun.fengwk.kkstudio.platform.harness.local.LocalTurnPreparation;
import fun.fengwk.kkstudio.platform.harness.http.HarnessTurnSubmissionService;
import fun.fengwk.kkstudio.platform.harness.http.TurnStartProbe;
import fun.fengwk.kkstudio.platform.harness.task.BuiltinHostPreparation;
import fun.fengwk.kkstudio.platform.i18n.MessageService;
import fun.fengwk.kkstudio.platform.orchestration.HarnessCommandAcceptanceOrchestrator;
import fun.fengwk.kkstudio.platform.orchestration.HarnessTurnAuthorization;
import fun.fengwk.kkstudio.platform.orchestration.ModelImageCountLimitResolver;
import fun.fengwk.kkstudio.platform.orchestration.SessionInitialSettings;
import fun.fengwk.kkstudio.web.StrictHttpJsonMapperTestSupport;
import fun.fengwk.kkstudio.web.advice.ProblemAdvice;

import java.util.Optional;
import java.util.UUID;

/** Turn admission errors retain their Problem wire contract at the HTTP boundary. */
class HarnessAcceptanceProblemWireTest {
  private final UUID thread = UUID.randomUUID();
  private final UUID turn = UUID.randomUUID();
  private final UUID key = UUID.randomUUID();
  private final StudioPrincipal actor =
      new StudioPrincipal(UUID.randomUUID(), "wire-test", StudioRole.USER);
  private HarnessRuntime runtime;
  private HarnessCommandAcceptanceOrchestrator acceptance;
  private MockMvc mvc;

  private static LocalTurnPreparation localTurns() {
    LocalTurnPreparation preparation = mock(LocalTurnPreparation.class);
    when(preparation.prepare(any(), any(), any(), any())).thenAnswer(call -> call.getArgument(0));
    return preparation;
  }

  @BeforeEach
  void setUp() {
    runtime = mock(HarnessRuntime.class);
    when(runtime.findActiveTurn(thread)).thenReturn(Optional.empty());
    acceptance = mock(HarnessCommandAcceptanceOrchestrator.class);
    PlatformTransactionManager transactions = mock(PlatformTransactionManager.class);
    when(transactions.getTransaction(any())).thenAnswer(call -> new SimpleTransactionStatus());
    HarnessTurnSubmissionService service =
        new HarnessTurnSubmissionService(
            runtime,
            mock(HarnessTurnAuthorization.class),
            mock(SessionInitialSettings.class),
            acceptance,
            mock(ModelImageCountLimitResolver.class),
            transactions,
            mock(BuiltinHostPreparation.class),
            localTurns(),
            mock(TurnStartProbe.class));
    mvc =
        MockMvcBuilders.standaloneSetup(new HarnessTurnController(service))
            .setCustomArgumentResolvers(new StudioPrincipalArgumentResolver())
            .defaultRequest(get("/").requestAttr(StudioBrowserSession.PRINCIPAL_ATTRIBUTE, actor))
            .setMessageConverters(StrictHttpJsonMapperTestSupport.httpMessageConverter())
            .setControllerAdvice(new ProblemAdvice(new MessageService()))
            .build();
  }

  @Test
  void inactiveTurnProducesConflictProblemWithStableReason() throws Exception {
    mvc.perform(
            post("/api/harness/threads/{threadId}/turns", thread)
                .header("Idempotency-Key", key)
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    "{\"turnId\":\""
                        + turn
                        + "\",\"contents\":[{\"type\":\"TEXT\",\"text\":\"hello\"}]}"))
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.code").value("conflict"))
        .andExpect(jsonPath("$.reason").value("TURN_TARGET_INACTIVE"));

    verifyNoInteractions(acceptance);
  }

  @Test
  void invalidTurnTargetIsRejectedBeforeRuntimeAdmission() throws Exception {
    mvc.perform(
            post("/api/harness/threads/{threadId}/turns", thread)
                .header("Idempotency-Key", key)
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    "{\"expectedHeadEntryId\":\"not-a-uuid\",\"agentId\":\""
                        + UUID.randomUUID()
                        + "\",\"contents\":[{\"type\":\"TEXT\",\"text\":\"hello\"}]}"))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.code").value("validation"));

    verifyNoInteractions(runtime, acceptance);
  }
}
