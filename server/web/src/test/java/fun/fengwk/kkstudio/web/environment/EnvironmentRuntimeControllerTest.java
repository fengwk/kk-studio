package fun.fengwk.kkstudio.web.environment;

import static fun.fengwk.kkstudio.web.WebTestIds.nextId;
import static org.hamcrest.Matchers.nullValue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.platform.account.AssetAccessState;
import fun.fengwk.kkstudio.platform.account.StudioBrowserSession;
import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.account.StudioPrincipalArgumentResolver;
import fun.fengwk.kkstudio.platform.account.role.StudioRole;
import fun.fengwk.kkstudio.platform.cluster.ClusterOwnerRoute;
import fun.fengwk.kkstudio.platform.cluster.NodeRpc;
import fun.fengwk.kkstudio.platform.environment.EnvironmentAccessQuery;
import fun.fengwk.kkstudio.platform.environment.cluster.EnvironmentNodeRpc;
import fun.fengwk.kkstudio.platform.environment.cluster.EnvironmentRuntimeRoutingService;
import fun.fengwk.kkstudio.platform.environment.dto.EnvironmentRuntimeConfigurationDTO;
import fun.fengwk.kkstudio.platform.environment.dto.EnvironmentRuntimeConfigurationErrorDTO;
import fun.fengwk.kkstudio.platform.environment.dto.EnvironmentRuntimeDTO;
import fun.fengwk.kkstudio.platform.environment.dto.EnvironmentRuntimeStatusDTO;
import fun.fengwk.kkstudio.platform.environment.dto.EnvironmentUpdateCommandStatus;
import fun.fengwk.kkstudio.platform.environment.dto.EnvironmentUpdateProgressDTO;
import fun.fengwk.kkstudio.platform.environment.dto.EnvironmentUpdateStartDTO;
import fun.fengwk.kkstudio.platform.environment.registry.EnvironmentOwnerRoutes;
import fun.fengwk.kkstudio.platform.environment.update.EnvironmentUpdateService;
import fun.fengwk.kkstudio.platform.i18n.MessageService;
import fun.fengwk.kkstudio.web.advice.ProblemAdvice;

import java.net.SocketTimeoutException;
import java.util.Optional;
import java.util.UUID;

/** Environment runtime/update-daemon 公开契约：只经 READY owner 读取或执行，缺少路由即 unavailable。 */
class EnvironmentRuntimeControllerTest {

  private static final Long ENV_ID = 9007199254741214L;
  private static final StudioPrincipal PRINCIPAL = new StudioPrincipal(nextId(), StudioRole.USER);
  private EnvironmentAccessQuery access;
  private EnvironmentUpdateService environmentUpdateService;
  private EnvironmentOwnerRoutes clusterNodeRegistry;
  private NodeRpc rpc;
  private MockMvc mockMvc;

  @BeforeEach
  void setUp() throws Exception {
    environmentUpdateService = mock(EnvironmentUpdateService.class);
    clusterNodeRegistry = mock(EnvironmentOwnerRoutes.class);
    rpc = mock(NodeRpc.class);
    when(clusterNodeRegistry.route(any()))
        .thenReturn(Optional.of(ClusterOwnerRoute.local(UUID.randomUUID())));
    when(clusterNodeRegistry.runtimeRoute(any()))
        .thenReturn(Optional.of(ClusterOwnerRoute.local(UUID.randomUUID())));

    EnvironmentRuntimeRoutingService routingService =
        new EnvironmentRuntimeRoutingService(environmentUpdateService, clusterNodeRegistry, rpc);
    access = mock(EnvironmentAccessQuery.class);
    when(access.find(ENV_ID))
        .thenReturn(Optional.of(new AssetAccessState(PRINCIPAL.userId(), false, true)));
    EnvironmentRuntimeController controller =
        new EnvironmentRuntimeController(routingService, access);
    mockMvc =
        MockMvcBuilders.standaloneSetup(controller)
            .setCustomArgumentResolvers(new StudioPrincipalArgumentResolver())
            .defaultRequest(
                get("/").requestAttr(StudioBrowserSession.PRINCIPAL_ATTRIBUTE, PRINCIPAL))
            .setControllerAdvice(new ProblemAdvice(new MessageService()))
            .build();
  }

  /** 意图：local owner 直接返回内存 runtime 快照，revision/status 与显式 null update 都按 wire 输出。 */
  @Test
  void runtimeEndpointReturnsCurrentSnapshotFromLocalOwner() throws Exception {
    when(environmentUpdateService.runtimeStatus(EnvironmentId.of(ENV_ID)))
        .thenReturn(runtimeStatus(7L, "1.0.9", null));

    mockMvc
        .perform(get("/api/platform/environments/" + ENV_ID + "/runtime"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.revision").value("7"))
        .andExpect(jsonPath("$.status.daemonVersion").value("1.0.9"))
        .andExpect(jsonPath("$.status.update").value(nullValue()))
        .andExpect(jsonPath("$.status.configuration.appliedVersion").value("3"))
        .andExpect(jsonPath("$.status.configuration.proxyUrl").value(nullValue()))
        .andExpect(jsonPath("$.status.configuration.error.version").value("4"))
        .andExpect(jsonPath("$.status.configuration.error.code").value("INVALID_LSP_COMMAND"))
        .andExpect(jsonPath("$.status.configuration.error.field").value("lsp"));
  }

  /** 意图：没有 READY owner 路由时明确返回 unavailable，不能伪造空 update 快照。 */
  @Test
  void runtimeEndpointReturnsUnavailableWithoutOwnerRoute() throws Exception {
    when(clusterNodeRegistry.runtimeRoute(any())).thenReturn(Optional.empty());

    mockMvc
        .perform(get("/api/platform/environments/" + ENV_ID + "/runtime"))
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.code").value("unavailable"));
  }

  /** 意图：非 owner 的 runtime 读取只向当前 owner 发出一次 NodeRpc，不回退本地服务。 */
  @Test
  void runtimeEndpointUsesOwnerSingleHop() throws Exception {
    ClusterOwnerRoute remote = ClusterOwnerRoute.remote(UUID.randomUUID());
    when(clusterNodeRegistry.runtimeRoute(any())).thenReturn(Optional.of(remote));
    when(rpc.call(eq(remote.nodeInstanceId()), eq(EnvironmentNodeRpc.RUNTIME_STATUS), any(), any()))
        .thenReturn(runtimeStatus(9L, "1.0.9", null));

    mockMvc
        .perform(get("/api/platform/environments/" + ENV_ID + "/runtime"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.revision").value("9"));
    verify(environmentUpdateService, never()).runtimeStatus(any());
  }

  /** 意图：start update 必须显式表达命令仅进入发送队列，不得让 UI 把发送前快照误报为已启动。 */
  @Test
  void startUpdateReturnsUnconfirmedCommandStatus() throws Exception {
    EnvironmentUpdateStartDTO started = new EnvironmentUpdateStartDTO();
    started.setCommandStatus(EnvironmentUpdateCommandStatus.SENT_UNCONFIRMED);
    started.setRuntimeStatus(runtimeStatus(7L, "1.0.9", null));
    when(environmentUpdateService.startUpdate(EnvironmentId.of(ENV_ID))).thenReturn(started);

    mockMvc
        .perform(post("/api/platform/environments/" + ENV_ID + "/update-daemon"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.commandStatus").value("SENT_UNCONFIRMED"))
        .andExpect(jsonPath("$.runtimeStatus.status.daemonVersion").value("1.0.9"));
  }

  /** 意图：非 owner 节点只向当前 owner 发出一次 NodeRpc，不在本地执行更新。 */
  @Test
  void updateUsesOwnerSingleHop() throws Exception {
    ClusterOwnerRoute remote = ClusterOwnerRoute.remote(UUID.randomUUID());
    when(clusterNodeRegistry.route(any())).thenReturn(Optional.of(remote));
    EnvironmentUpdateStartDTO started = new EnvironmentUpdateStartDTO();
    started.setCommandStatus(EnvironmentUpdateCommandStatus.SENT_UNCONFIRMED);
    started.setRuntimeStatus(runtimeStatus(8L, "1.0.9", null));
    when(rpc.call(eq(remote.nodeInstanceId()), eq(EnvironmentNodeRpc.START_UPDATE), any(), any()))
        .thenReturn(started);

    mockMvc
        .perform(post("/api/platform/environments/" + ENV_ID + "/update-daemon"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.commandStatus").value("SENT_UNCONFIRMED"));
    verify(environmentUpdateService, never()).startUpdate(any());
  }

  @Test
  void admittedUpdateTimeoutKeepsUnavailableContractWithUncertainOutcomeDetail() throws Exception {
    ClusterOwnerRoute remote = ClusterOwnerRoute.remote(UUID.randomUUID());
    when(clusterNodeRegistry.route(any())).thenReturn(Optional.of(remote));
    when(rpc.call(eq(remote.nodeInstanceId()), eq(EnvironmentNodeRpc.START_UPDATE), any(), any()))
        .thenThrow(new NodeRpc.Unavailable(true, new SocketTimeoutException()));

    mockMvc
        .perform(post("/api/platform/environments/" + ENV_ID + "/update-daemon"))
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.code").value("unavailable"))
        .andExpect(jsonPath("$.reason").value("ENVIRONMENT_UNAVAILABLE"))
        .andExpect(
            jsonPath("$.detail")
                .value(
                    "The update command may have been sent. Check the environment runtime status first."));
  }

  /** Even a Studio administrator cannot read or update another user's Environment. */
  @Test
  void deniesCrossOwnerDiagnosticsAndUpdate() throws Exception {
    StudioPrincipal admin = new StudioPrincipal(nextId(), StudioRole.ADMIN);
    mockMvc
        .perform(
            get("/api/platform/environments/" + ENV_ID + "/runtime")
                .requestAttr(StudioBrowserSession.PRINCIPAL_ATTRIBUTE, admin))
        .andExpect(status().isNotFound());
    mockMvc
        .perform(
            post("/api/platform/environments/" + ENV_ID + "/update-daemon")
                .requestAttr(StudioBrowserSession.PRINCIPAL_ATTRIBUTE, admin))
        .andExpect(status().isNotFound());
    verify(clusterNodeRegistry, never()).runtimeRoute(any());
    verify(clusterNodeRegistry, never()).route(any());
  }

  private static EnvironmentRuntimeStatusDTO runtimeStatus(
      long revision, String daemonVersion, EnvironmentUpdateProgressDTO update) {
    EnvironmentRuntimeDTO status = new EnvironmentRuntimeDTO();
    status.setDaemonVersion(daemonVersion);
    status.setUpdate(update);
    EnvironmentRuntimeConfigurationDTO configuration = new EnvironmentRuntimeConfigurationDTO();
    configuration.setAppliedVersion(3L);
    EnvironmentRuntimeConfigurationErrorDTO error = new EnvironmentRuntimeConfigurationErrorDTO();
    error.setVersion(4L);
    error.setCode("INVALID_LSP_COMMAND");
    error.setField("lsp");
    configuration.setError(error);
    status.setConfiguration(configuration);
    EnvironmentRuntimeStatusDTO snapshot = new EnvironmentRuntimeStatusDTO();
    snapshot.setRevision(revision);
    snapshot.setStatus(status);
    return snapshot;
  }
}
