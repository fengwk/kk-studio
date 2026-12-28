package fun.fengwk.kkstudio.web.controller;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import org.junit.jupiter.api.BeforeEach;
import org.springframework.http.converter.json.JacksonJsonHttpMessageConverter;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.platform.account.StudioBrowserSession;
import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.account.StudioPrincipalArgumentResolver;
import fun.fengwk.kkstudio.platform.account.role.StudioRole;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentRuntimeReader;
import fun.fengwk.kkstudio.platform.environment.EnvironmentService;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries;
import fun.fengwk.kkstudio.platform.harness.access.HarnessTurnAuthorization;
import fun.fengwk.kkstudio.platform.harness.access.HarnessVisibility;
import fun.fengwk.kkstudio.platform.harness.access.ThreadOperationAdmission;
import fun.fengwk.kkstudio.platform.harness.builtin.query.RequestSummaryService;
import fun.fengwk.kkstudio.platform.harness.http.HarnessRequestSummaryController;
import fun.fengwk.kkstudio.platform.harness.http.HarnessThreadController;
import fun.fengwk.kkstudio.platform.harness.http.HarnessThreadService;
import fun.fengwk.kkstudio.platform.harness.http.HarnessTurnSubmissionService;
import fun.fengwk.kkstudio.platform.harness.local.LocalRuntimeCapabilityProjection;
import fun.fengwk.kkstudio.platform.harness.local.LocalSubagentQuery;
import fun.fengwk.kkstudio.platform.harness.response.HarnessResponseCatalog;
import fun.fengwk.kkstudio.platform.harness.store.HarnessThreadTreeActorQuery;
import fun.fengwk.kkstudio.platform.harness.thread.query.EnvironmentWaitProjectionService;
import fun.fengwk.kkstudio.platform.harness.thread.query.UsageCostProjectionService;
import fun.fengwk.kkstudio.platform.i18n.MessageService;
import fun.fengwk.kkstudio.platform.interaction.InteractionService;
import fun.fengwk.kkstudio.platformtest.harness.HarnessRuntimeTestFixtures;
import fun.fengwk.kkstudio.web.StrictHttpJsonMapperTestSupport;
import fun.fengwk.kkstudio.web.advice.ProblemAdvice;

import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Thread API 端点族测试的公共装配：真实应用服务 + mocked Runtime/投影/交互，MockMvc 只挂统一错误 advice。
 *
 * <p>各端点族测试只保留自己的行为断言；费用投影默认无计价事实，单个用例再按 entry id 指定。
 */
abstract class HarnessThreadControllerTestSupport {

  protected HarnessRuntime runtime;
  protected RequestSummaryService requestSummaryService;
  protected InteractionService interactionService;
  protected UsageCostProjectionService usageCostProjectionService;
  protected HarnessThreadService threadService;
  protected HarnessResponseCatalog responseCatalog;
  protected EnvironmentService environmentService;
  protected HarnessVisibility visibility;
  protected HarnessTurnAuthorization turnAuthorization;
  protected AgentRuntimeReader catalogAgents;
  protected EnvironmentHostQueries hostQueries;
  protected TurnIdentity activeTurn;
  protected PlatformTransactionManager transactionManager;
  protected MockMvc mockMvc;
  protected static final StudioPrincipal PRINCIPAL = new StudioPrincipal(id(1), StudioRole.USER);

  @BeforeEach
  void setUpThreadController() {
    runtime = mock(HarnessRuntime.class);
    requestSummaryService = mock(RequestSummaryService.class);
    interactionService = mock(InteractionService.class);
    usageCostProjectionService = mock(UsageCostProjectionService.class);
    environmentService = mock(EnvironmentService.class);
    visibility = mock(HarnessVisibility.class);
    turnAuthorization = mock(HarnessTurnAuthorization.class);
    catalogAgents = mock(AgentRuntimeReader.class);
    hostQueries = mock(EnvironmentHostQueries.class);
    responseCatalog = mock(HarnessResponseCatalog.class);
    when(responseCatalog.lookup(any(), any(), any()))
        .thenReturn(
            new HarnessResponseCatalog.Lookup(
                Map.of(),
                Map.of(),
                Map.of(),
                Map.of(),
                driver -> Set.of("modelId", "variant", "model", "effort")));
    activeTurn = mock(TurnIdentity.class);
    when(activeTurn.controlId()).thenReturn(id(500));
    when(runtime.findActiveTurn(any(UUID.class))).thenReturn(Optional.of(activeTurn));
    when(runtime.requireThreadTurnIdentity(any(UUID.class), eq(id(500)))).thenReturn(activeTurn);
    transactionManager = mock(PlatformTransactionManager.class);
    when(transactionManager.getTransaction(any()))
        .thenAnswer(call -> new SimpleTransactionStatus());
    when(usageCostProjectionService.project(any(), any())).thenReturn(Map.of());
    threadService =
        new HarnessThreadService(
            runtime,
            usageCostProjectionService,
            new EnvironmentWaitProjectionService(runtime, environmentService),
            mock(HarnessThreadTreeActorQuery.class),
            visibility,
            turnAuthorization,
            catalogAgents,
            responseCatalog,
            mock(HarnessTurnSubmissionService.class),
            mock(LocalRuntimeCapabilityProjection.class),
            hostQueries,
            mock(LocalSubagentQuery.class),
            transactionManager,
            mock(ThreadOperationAdmission.class));
    HarnessThreadController controller =
        new HarnessThreadController(threadService, interactionService);
    mockMvc =
        MockMvcBuilders.standaloneSetup(
                controller, new HarnessRequestSummaryController(requestSummaryService, visibility))
            .setCustomArgumentResolvers(new StudioPrincipalArgumentResolver())
            .defaultRequest(
                get("/").requestAttr(StudioBrowserSession.PRINCIPAL_ATTRIBUTE, PRINCIPAL))
            .setMessageConverters(
                new JacksonJsonHttpMessageConverter(StrictHttpJsonMapperTestSupport.strictHttp()))
            .setControllerAdvice(new ProblemAdvice(new MessageService()))
            .build();
  }

  protected static UUID id(long value) {
    return HarnessRuntimeTestFixtures.id(value);
  }

  protected static String idText(long value) {
    return HarnessRuntimeTestFixtures.idText(value);
  }
}
