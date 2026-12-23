package fun.fengwk.kkstudio.web.controller;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.MediaType;
import org.springframework.http.converter.json.JacksonJsonHttpMessageConverter;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

import fun.fengwk.kkstudio.harness.api.TurnCommand;
import fun.fengwk.kkstudio.harness.api.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.TurnReceipt;
import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageRole;
import fun.fengwk.kkstudio.harness.api.session.TextMessageContent;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.platform.account.StudioBrowserSession;
import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.account.StudioPrincipalArgumentResolver;
import fun.fengwk.kkstudio.platform.account.dto.StudioRole;
import fun.fengwk.kkstudio.platform.harness.http.HarnessTurnController;
import fun.fengwk.kkstudio.platform.harness.http.HarnessTurnSubmissionService;
import fun.fengwk.kkstudio.platform.harness.http.TurnStartProbe;
import fun.fengwk.kkstudio.platform.harness.task.TurnPreparation;
import fun.fengwk.kkstudio.platform.i18n.MessageService;
import fun.fengwk.kkstudio.platform.orchestration.CatalogAgentSnapshotAdapter;
import fun.fengwk.kkstudio.platform.orchestration.HarnessCommandAcceptanceOrchestrator;
import fun.fengwk.kkstudio.platform.orchestration.HarnessTurnAuthorization;
import fun.fengwk.kkstudio.platform.orchestration.ModelImageCountLimitResolver;
import fun.fengwk.kkstudio.platform.orchestration.SessionInitialSettings;
import fun.fengwk.kkstudio.platformtest.harness.HarnessRuntimeTestFixtures;
import fun.fengwk.kkstudio.web.StrictHttpJsonMapperTestSupport;
import fun.fengwk.kkstudio.web.advice.ProblemAdvice;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** HTTP contract for the turn-scoped input endpoint replacing the removed command-batch route. */
class HarnessTurnControllerTest {

  private static final UUID THREAD = id(12);
  private static final UUID TURN = id(13);
  private static final UUID KEY = id(14);
  private static final UUID ACTOR_ID = id(20);
  private static final StudioPrincipal ACTOR =
      new StudioPrincipal(ACTOR_ID, "tester", StudioRole.USER);

  private HarnessRuntime runtime;
  private HarnessTurnAuthorization authorization;
  private HarnessCommandAcceptanceOrchestrator acceptance;
  private SessionInitialSettings settings;
  private TurnPreparation turnPreparation;
  private TurnIdentity activeTurn;
  private MockMvc mockMvc;

  @BeforeEach
  void setUp() {
    runtime = mock(HarnessRuntime.class);
    authorization = mock(HarnessTurnAuthorization.class);
    acceptance = mock(HarnessCommandAcceptanceOrchestrator.class);
    settings = mock(SessionInitialSettings.class);
    ModelImageCountLimitResolver imageLimits = mock(ModelImageCountLimitResolver.class);
    PlatformTransactionManager transactions = mock(PlatformTransactionManager.class);
    when(transactions.getTransaction(any())).thenAnswer(call -> new SimpleTransactionStatus());
    activeTurn = turnIdentity();
    when(runtime.findActiveTurn(THREAD)).thenReturn(Optional.of(activeTurn));
    when(imageLimits.resolve(activeTurn)).thenReturn(null);
    when(imageLimits.resolve(activeTurn.agent())).thenReturn(null);
    turnPreparation = mock(TurnPreparation.class);
    HarnessTurnSubmissionService service =
        new HarnessTurnSubmissionService(
            runtime,
            authorization,
            mock(CatalogAgentSnapshotAdapter.class),
            settings,
            acceptance,
            imageLimits,
            transactions,
            turnPreparation,
            mock(TurnStartProbe.class));
    mockMvc =
        MockMvcBuilders.standaloneSetup(new HarnessTurnController(service))
            .setCustomArgumentResolvers(new StudioPrincipalArgumentResolver())
            .defaultRequest(get("/").requestAttr(StudioBrowserSession.PRINCIPAL_ATTRIBUTE, ACTOR))
            .setMessageConverters(
                new JacksonJsonHttpMessageConverter(StrictHttpJsonMapperTestSupport.strictHttp()))
            .setControllerAdvice(new ProblemAdvice(new MessageService()))
            .build();
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void appendsOrReplaysWithFrozenAuthorization(boolean targetStillActive) throws Exception {
    TurnCommand.Append expectedCommand =
        new TurnCommand.Append(
            THREAD,
            ACTOR_ID,
            KEY,
            TURN,
            new AgentMessage(AgentMessageRole.USER, List.of(new TextMessageContent("hello"))));
    if (!targetStillActive) {
      when(runtime.findActiveTurn(THREAD)).thenReturn(Optional.empty());
      when(runtime.findAcceptedAppendAuthorization(expectedCommand))
          .thenReturn(Optional.of(activeTurn));
    }
    TurnReceipt receipt = new TurnReceipt(id(21), THREAD, 4, TURN);
    when(acceptance.submitTurn(expectedCommand, null, activeTurn)).thenReturn(receipt);

    mockMvc
        .perform(
            post("/api/harness/threads/{threadId}/turns", THREAD)
                .header("Idempotency-Key", KEY)
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    "{\"turnId\":\""
                        + TURN
                        + "\",\"contents\":[{\"type\":\"TEXT\",\"text\":\"hello\"}]}"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.sessionId").value(id(21).toString()))
        .andExpect(jsonPath("$.threadId").value(THREAD.toString()))
        .andExpect(jsonPath("$.commandSequence").value(4))
        .andExpect(jsonPath("$.turnId").value(TURN.toString()));

    verify(authorization).lockActive(ACTOR_ID, THREAD, activeTurn);
    verify(acceptance).submitTurn(eq(expectedCommand), isNull(), eq(activeTurn));
  }

  @Test
  void startsOnlyAfterLockingAssetsAndResolvingTheAuthorizedSnapshot() throws Exception {
    UUID agentId = activeTurn.agent().agentId();
    var grant =
        new HarnessTurnAuthorization.Grant(
            ACTOR_ID, activeTurn.placement(), activeTurn.authorizationSource());
    var expected =
        new TurnCommand.Start(
            THREAD,
            ACTOR_ID,
            KEY,
            activeTurn.acceptedHeadEntryId(),
            agentId,
            null,
            new AgentMessage(AgentMessageRole.USER, List.of(new TextMessageContent("hello"))),
            activeTurn.agent(),
            grant.placement(),
            grant.authorizationSource());
    when(authorization.lockStart(ACTOR_ID, THREAD, agentId)).thenReturn(grant);
    when(settings.resolve(agentId, ACTOR_ID, null)).thenReturn(activeTurn.agent());
    var selection =
        new TurnPreparation.Selection(
            TurnPreparation.Purpose.MESSAGE,
            ACTOR_ID,
            new TurnPreparation.Target(id(25), THREAD),
            grant.authorizationSource(),
            grant.placement(),
            activeTurn.agent(),
            null,
            null,
            null);
    var prepared = new TurnPreparation.Prepared(selection, null, null, null, null, null);
    when(runtime.findThreadSessionId(THREAD)).thenReturn(Optional.of(id(25)));
    when(turnPreparation.select(any(), any(), any(), any(), any(), any())).thenReturn(selection);
    when(turnPreparation.prepare(selection)).thenReturn(prepared);
    when(turnPreparation.freeze(prepared, selection)).thenReturn(activeTurn.agent());
    when(acceptance.submitTurn(expected, null, null))
        .thenReturn(new TurnReceipt(id(21), THREAD, 1, TURN));

    mockMvc
        .perform(
            post("/api/harness/threads/{threadId}/turns", THREAD)
                .header("Idempotency-Key", KEY)
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    """
                {"expectedHeadEntryId":"%s","agentId":"%s","contents":[{"type":"TEXT","text":"hello"}]}
                """
                        .formatted(activeTurn.acceptedHeadEntryId(), agentId)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.turnId").value(TURN.toString()));

    var order = inOrder(authorization, settings, acceptance);
    order.verify(authorization).lockStart(ACTOR_ID, THREAD, agentId);
    order.verify(settings).resolve(agentId, ACTOR_ID, null);
    order.verify(acceptance).submitTurn(expected, null, null);
  }

  @Test
  void malformedTurnInputAndMissingIdempotencyHeaderFailAtTheHttpBoundary() throws Exception {
    mockMvc
        .perform(
            post("/api/harness/threads/{threadId}/turns", THREAD)
                .header("Idempotency-Key", KEY)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"turnId\":\"" + TURN + "\",\"contents\":[{\"type\":\"UNKNOWN\"}]}"))
        .andExpect(status().isBadRequest());
    mockMvc
        .perform(
            post("/api/harness/threads/{threadId}/turns", THREAD)
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    "{\"turnId\":\""
                        + TURN
                        + "\",\"contents\":[{\"type\":\"TEXT\",\"text\":\"hello\"}]}"))
        .andExpect(status().isBadRequest());

    verifyNoInteractions(runtime, authorization, acceptance);
  }

  private static TurnIdentity turnIdentity() {
    BranchSettings settings = HarnessRuntimeTestFixtures.settings();
    return new TurnIdentity(
        TURN,
        ACTOR_ID,
        new TurnIdentity.AgentSnapshot(id(22), ACTOR_ID, "v1", "builtin", settings, "{}"),
        new TurnIdentity.Placement(id(23), "/workspace"),
        "authorization",
        id(24),
        0);
  }

  private static UUID id(long value) {
    return new UUID(0L, value);
  }
}
