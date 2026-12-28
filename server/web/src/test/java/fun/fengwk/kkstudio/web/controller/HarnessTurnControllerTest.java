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
import fun.fengwk.kkstudio.harness.api.TurnReceipt;
import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageRole;
import fun.fengwk.kkstudio.harness.api.session.TextMessageContent;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.platform.account.StudioBrowserSession;
import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.account.StudioPrincipalArgumentResolver;
import fun.fengwk.kkstudio.platform.account.role.StudioRole;
import fun.fengwk.kkstudio.platform.catalog.definition.Agent;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentConfig;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentRuntime;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentRuntimeReader;
import fun.fengwk.kkstudio.platform.catalog.model.ModelImageCountLimitResolver;
import fun.fengwk.kkstudio.platform.harness.access.HarnessTurnAuthorization;
import fun.fengwk.kkstudio.platform.harness.access.ThreadOperationAdmission;
import fun.fengwk.kkstudio.platform.harness.http.HarnessTurnController;
import fun.fengwk.kkstudio.platform.harness.http.HarnessTurnSubmissionService;
import fun.fengwk.kkstudio.platform.harness.http.TurnStartProbe;
import fun.fengwk.kkstudio.platform.harness.task.TurnPreparation;
import fun.fengwk.kkstudio.platform.i18n.MessageService;
import fun.fengwk.kkstudio.platform.orchestration.HarnessCommandAcceptanceOrchestrator;
import fun.fengwk.kkstudio.web.StrictHttpJsonMapperTestSupport;
import fun.fengwk.kkstudio.web.advice.ProblemAdvice;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** HTTP contract for the turn-scoped input endpoint replacing the removed command-batch route. */
class HarnessTurnControllerTest {

  private static final UUID THREAD = id(12);
  private static final UUID TURN = id(13);
  private static final UUID EXPECTED_HEAD = id(24);
  private static final UUID KEY = id(14);
  private static final UUID ACTOR_ID = id(20);
  private static final StudioPrincipal ACTOR = new StudioPrincipal(ACTOR_ID, StudioRole.USER);

  private HarnessRuntime runtime;
  private HarnessTurnAuthorization authorization;
  private HarnessCommandAcceptanceOrchestrator acceptance;
  private AgentRuntimeReader agents;
  private AgentRuntime agentRuntime;
  private TurnPreparation turnPreparation;
  private TurnIdentity activeTurn;
  private MockMvc mockMvc;

  @BeforeEach
  void setUp() {
    runtime = mock(HarnessRuntime.class);
    authorization = mock(HarnessTurnAuthorization.class);
    acceptance = mock(HarnessCommandAcceptanceOrchestrator.class);
    agents = mock(AgentRuntimeReader.class);
    ModelImageCountLimitResolver imageLimits = mock(ModelImageCountLimitResolver.class);
    when(imageLimits.resolve(any(), any())).thenReturn(null);
    PlatformTransactionManager transactions = mock(PlatformTransactionManager.class);
    when(transactions.getTransaction(any())).thenAnswer(call -> new SimpleTransactionStatus());
    activeTurn = turnIdentity();
    Agent agent =
        Agent.builder()
            .id(activeTurn.agent().agentId())
            .ownerUserId(activeTurn.agent().ownerId())
            .name("agent")
            .config(new AgentConfig.Builtin(null, null, null, List.of()))
            .version(1L)
            .build();
    agentRuntime = new AgentRuntime(agent, null, null, List.of(), null);
    when(agents.resolve(activeTurn.agent().agentId(), null)).thenReturn(agentRuntime);
    when(agents.readCurrent(activeTurn.agent().agentId(), activeTurn.agent().ownerId(), null))
        .thenReturn(agentRuntime);
    when(runtime.findActiveTurn(THREAD)).thenReturn(Optional.of(activeTurn));
    when(runtime.findCurrentSettings(THREAD))
        .thenReturn(Optional.of(new BranchSettings(activeTurn.agent().agentId(), null)));
    turnPreparation = mock(TurnPreparation.class);
    HarnessTurnSubmissionService service =
        new HarnessTurnSubmissionService(
            runtime,
            authorization,
            agents,
            acceptance,
            imageLimits,
            transactions,
            turnPreparation,
            mock(TurnStartProbe.class),
            mock(ThreadOperationAdmission.class));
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
                    "{\"controlId\":\""
                        + TURN
                        + "\",\"contents\":[{\"type\":\"TEXT\",\"text\":\"hello\"}]}"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.sessionId").value(id(21).toString()))
        .andExpect(jsonPath("$.threadId").value(THREAD.toString()))
        .andExpect(jsonPath("$.commandSequence").value(4))
        .andExpect(jsonPath("$.controlId").value(TURN.toString()));

    verify(authorization).lockActive(ACTOR_ID, THREAD, activeTurn);
    verify(acceptance).submitTurn(eq(expectedCommand), isNull(), eq(activeTurn));
  }

  @Test
  void startsOnlyAfterLockingAssetsAndResolvingTheAuthorizedSnapshot() throws Exception {
    UUID agentId = activeTurn.agent().agentId();
    var grant =
        new HarnessTurnAuthorization.Grant(ACTOR_ID, activeTurn.placement(), activeTurn.spaceId());
    var expected =
        new TurnCommand.Start(
            THREAD,
            ACTOR_ID,
            KEY,
            EXPECTED_HEAD,
            null,
            new AgentMessage(AgentMessageRole.USER, List.of(new TextMessageContent("hello"))),
            activeTurn.agent(),
            grant.placement(),
            grant.spaceId(),
            "{}");
    when(authorization.lockStart(ACTOR_ID, THREAD, agentId)).thenReturn(grant);
    var selection =
        new TurnPreparation.Selection(
            TurnPreparation.Purpose.MESSAGE,
            ACTOR_ID,
            new TurnPreparation.Target(id(25), THREAD),
            grant.spaceId(),
            grant.placement(),
            agentRuntime,
            null,
            null);
    var prepared = new TurnPreparation.Prepared(selection, null, null, null, null, null);
    when(runtime.findThreadSessionId(THREAD)).thenReturn(Optional.of(id(25)));
    when(turnPreparation.select(any(), any(), any(), any(), any(), any())).thenReturn(selection);
    when(turnPreparation.prepare(selection)).thenReturn(prepared);
    when(turnPreparation.freeze(prepared, selection)).thenReturn("{}");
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
                        .formatted(EXPECTED_HEAD, agentId)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.controlId").value(TURN.toString()));

    var order = inOrder(authorization, agents, acceptance);
    order.verify(authorization).lockStart(ACTOR_ID, THREAD, agentId);
    order.verify(agents).resolve(agentId, null);
    order.verify(acceptance).submitTurn(expected, null, null);
  }

  @Test
  void malformedTurnInputAndMissingIdempotencyHeaderFailAtTheHttpBoundary() throws Exception {
    mockMvc
        .perform(
            post("/api/harness/threads/{threadId}/turns", THREAD)
                .header("Idempotency-Key", KEY)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"controlId\":\"" + TURN + "\",\"contents\":[{\"type\":\"UNKNOWN\"}]}"))
        .andExpect(status().isBadRequest());
    mockMvc
        .perform(
            post("/api/harness/threads/{threadId}/turns", THREAD)
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    "{\"controlId\":\""
                        + TURN
                        + "\",\"contents\":[{\"type\":\"TEXT\",\"text\":\"hello\"}]}"))
        .andExpect(status().isBadRequest());
    mockMvc
        .perform(
            post("/api/harness/threads/{threadId}/turns", THREAD)
                .header("Idempotency-Key", UUID.randomUUID())
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    "{\"turnId\":\""
                        + TURN
                        + "\",\"contents\":[{\"type\":\"TEXT\",\"text\":\"hello\"}]}"))
        .andExpect(status().isBadRequest());

    verifyNoInteractions(runtime, authorization, acceptance);
  }

  private static TurnIdentity turnIdentity() {
    return new TurnIdentity(
        TURN,
        ACTOR_ID,
        new UUID(0L, 999L),
        new TurnIdentity.AgentRef(id(22), ACTOR_ID, "builtin"),
        new TurnIdentity.Placement(id(23), new UUID(0L, 998L), "/workspace"),
        List.of(),
        0);
  }

  private static UUID id(long value) {
    return new UUID(0L, value);
  }
}
