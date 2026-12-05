package fun.fengwk.kkstudio.web.canvas;

import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import static org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import fun.fengwk.kkstudio.canvas.CanvasFunctionRun;
import fun.fengwk.kkstudio.canvas.CanvasFunctionRunStatus;
import fun.fengwk.kkstudio.canvas.CanvasFunctionUnknownResolution;
import fun.fengwk.kkstudio.canvas.CanvasFunctionVersion;
import fun.fengwk.kkstudio.canvas.function.CanvasFunctionAdapter;
import fun.fengwk.kkstudio.canvas.function.CanvasFunctionCatalog;
import fun.fengwk.kkstudio.canvas.function.CanvasFunctionDefinition;
import fun.fengwk.kkstudio.canvas.function.CanvasFunctionExecutionContext;
import fun.fengwk.kkstudio.canvas.function.CanvasFunctionFrozenRun;
import fun.fengwk.kkstudio.canvas.function.CanvasFunctionOutputSpec;
import fun.fengwk.kkstudio.canvas.function.CanvasFunctionReferencePolicy;
import fun.fengwk.kkstudio.canvas.function.CanvasJson;
import fun.fengwk.kkstudio.canvas.function.CanvasResourceKind;
import fun.fengwk.kkstudio.canvas.http.CanvasFunctionController;
import fun.fengwk.kkstudio.canvas.infra.dto.CanvasDtoMapper;
import fun.fengwk.kkstudio.canvas.infra.function.CanvasFunctionService;
import fun.fengwk.kkstudio.canvas.infra.platform.PluginCanvasFunctionCatalogSource;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.platform.account.StudioBrowserSession;
import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.account.StudioPrincipalArgumentResolver;
import fun.fengwk.kkstudio.platform.account.StudioRole;
import fun.fengwk.kkstudio.platform.i18n.MessageService;
import fun.fengwk.kkstudio.platform.orchestration.ChatSpaceAccess;
import fun.fengwk.kkstudio.platform.orchestration.ChatSpaceRelations.ItemKind;
import fun.fengwk.kkstudio.platform.orchestration.ChatSpaceRelations.Placement;
import fun.fengwk.kkstudio.platform.storage.service.StorageBlobManager;
import fun.fengwk.kkstudio.web.StrictHttpJsonMapperTestSupport;
import fun.fengwk.kkstudio.web.advice.ProblemAdvice;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Function 目录/run HTTP 契约、状态码与 stateJson 隔离。
 *
 * <p>目录只暴露函数名、说明、args schema 与引用限制：没有 model/provider/prompt 身份，也没有任何后端实现细节（endpoint、workflow、
 * parameters）。UNKNOWN 只能通过 resolve 解除，且必须携带人工核查事实。
 */
class CanvasFunctionControllerTest {

  private static final Instant NOW = Instant.parse("2026-08-10T00:00:00Z");
  private static final UUID CANVAS = new UUID(0L, 1L);
  private static final UUID NODE = new UUID(0L, 2L);
  private static final UUID REQUEST = new UUID(0L, 3L);
  private static final String VERIFICATION = "checked the provider console";
  private static final StudioPrincipal PRINCIPAL =
      new StudioPrincipal(new UUID(0L, 9L), "function-test", StudioRole.USER);

  private static final String RUN_PATH =
      "/api/canvas/canvases/" + CANVAS + "/nodes/" + NODE + "/function-run";

  private MockMvc mockMvc;
  private CanvasFunctionService runtimeService;
  private TestCatalogSource catalogSource;
  private ChatSpaceAccess chatSpaceAccess;

  @BeforeEach
  void setUp() {
    runtimeService = mock(CanvasFunctionService.class);
    chatSpaceAccess = mock(ChatSpaceAccess.class);
    when(chatSpaceAccess.visiblePlacement(PRINCIPAL.userId(), ItemKind.CANVAS, CANVAS))
        .thenReturn(Optional.of(new Placement(UUID.randomUUID(), null, null)));
    install(adapter("fake-image", true, null));
  }

  /** 以给定适配器重建 HTTP 边界；仅用于目录可用性断言。 */
  private void install(CanvasFunctionAdapter adapter) {
    catalogSource = new TestCatalogSource(CanvasFunctionCatalog.from(List.of(adapter)));
    mockMvc =
        standaloneSetup(
                new CanvasFunctionController(
                    catalogSource.source(),
                    runtimeService,
                    new CanvasDtoMapper(mock(StorageBlobManager.class)),
                    chatSpaceAccess))
            .setCustomArgumentResolvers(new StudioPrincipalArgumentResolver())
            .setControllerAdvice(new ProblemAdvice(new MessageService()))
            .setMessageConverters(StrictHttpJsonMapperTestSupport.httpMessageConverter())
            .build();
  }

  /** 测试意图：目录以函数名 + args schema 为身份，并暴露该函数定义版本。 */
  @Test
  void listsFunctionsByNameAndArgsSchema() throws Exception {
    mockMvc
        .perform(withPrincipal(get("/api/canvas/functions")))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.length()").value(1))
        .andExpect(jsonPath("$[0].name").value("fake-image"))
        .andExpect(jsonPath("$[0].description").value("Fake Image"))
        .andExpect(jsonPath("$[0].argsSchema.type").value("object"))
        .andExpect(jsonPath("$[0].argsSchema.properties.prompt.type").value("string"))
        .andExpect(jsonPath("$[0].outputs.length()").value(1))
        .andExpect(jsonPath("$[0].outputs[0].kind").value("IMAGE"))
        .andExpect(jsonPath("$[0].outputs[0].name").doesNotExist())
        .andExpect(jsonPath("$[0].referencePolicy.allowedKinds[0]").value("IMAGE"))
        .andExpect(jsonPath("$[0].available").value(true))
        .andExpect(jsonPath("$[0].unavailableReason").value(nullValue()))
        .andExpect(jsonPath("$[0].version.length()").value(1))
        .andExpect(
            jsonPath("$[0].version.definitionFingerprint")
                .value(expectedVersion().definitionFingerprint()));
    // 目录以认证用户租用，并在响应前释放。
    verify(catalogSource.source()).acquire(PRINCIPAL.userId());
    assertEquals(1, catalogSource.acquireCalls());
    assertEquals(0, catalogSource.openLeases());
  }

  /** 测试意图：expectedVersion 必填且形状严格；非法 fingerprint 或未知字段都在边界处 400，不触达应用服务。 */
  @Test
  void startRequiresWellFormedExpectedVersion() throws Exception {
    for (String body :
        new String[] {
          "{\"requestId\":\"request-1\"}",
          "{\"requestId\":\"request-1\",\"expectedVersion\":null}",
          "{\"requestId\":\"request-1\",\"expectedVersion\":{}}",
          "{\"requestId\":\"request-1\",\"expectedVersion\":{\"definitionFingerprint\":\""
              + "A".repeat(64)
              + "\"}}",
          "{\"requestId\":\"request-1\",\"expectedVersion\":{\"definitionFingerprint\":\"abc\"}}",
          "{\"requestId\":\"request-1\",\"expectedVersion\":{\"unknownField\":\"1\","
              + "\"definitionFingerprint\":\""
              + "a".repeat(64)
              + "\"}}",
        }) {
      mockMvc
          .perform(
              withPrincipal(post(RUN_PATH)).contentType(MediaType.APPLICATION_JSON).content(body))
          .andExpect(status().isBadRequest());
    }
    verify(runtimeService, never()).start(any(), any(), any(), any(), any());
  }

  /** 测试意图：expectedVersion 的 fingerprint 只能是 JSON 字符串；number/bool/array/null 一律在边界拒绝。 */
  @Test
  void expectedVersionRejectsNonStringFingerprint() throws Exception {
    for (String value : new String[] {"123", "true", "[\"x\"]", "null"}) {
      mockMvc
          .perform(
              withPrincipal(post(RUN_PATH))
                  .contentType(MediaType.APPLICATION_JSON)
                  .content(
                      "{\"requestId\":\"request-1\",\"expectedVersion\":{\"definitionFingerprint\":"
                          + value
                          + "}}"))
          .andExpect(status().isBadRequest());
    }
    verify(runtimeService, never()).start(any(), any(), any(), any(), any());
  }

  /** 测试意图：目录已变化时应用服务返回的 409 原样映射，客户端据此刷新目录而不是静默重试。 */
  @Test
  void mapsCatalogChangedConflictTo409() throws Exception {
    when(runtimeService.start(any(), any(), anyString(), any(), any()))
        .thenThrow(
            DomainException.conflict(
                "FUNCTION_RUN_CONFLICT",
                "Canvas Function catalog changed; refresh the directory before starting"
                    + " this function"));

    mockMvc.perform(start("request-1")).andExpect(status().isConflict());
  }

  /** 测试意图：cancel 只携带 requestId；start 的 expectedVersion 不能混进 cancel wire。 */
  @Test
  void cancelBodyStaysRequestIdOnly() throws Exception {
    when(runtimeService.cancel(CANVAS, NODE, "request-1", PRINCIPAL))
        .thenReturn(run(CanvasFunctionRunStatus.CANCELLED, "CANCELLED"));

    mockMvc
        .perform(
            withPrincipal(post(RUN_PATH + "/cancel"))
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"requestId\":\"request-1\"}"))
        .andExpect(status().isOk());
    verify(runtimeService).cancel(CANVAS, NODE, "request-1", PRINCIPAL);
    verify(runtimeService, never()).start(any(), any(), any(), any(), any());

    mockMvc
        .perform(
            withPrincipal(post(RUN_PATH + "/cancel"))
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    "{\"requestId\":\"request-1\",\"expectedVersion\":{"
                        + "\"definitionFingerprint\":\""
                        + expectedVersion().definitionFingerprint()
                        + "\"}}"))
        .andExpect(status().isBadRequest());
  }

  /** 测试意图：已安装但未配置的插件函数仍出现在目录，只以 available=false + 原因报告，绝不假装可执行。 */
  @Test
  void reportsInstalledButUnavailableFunctionsWithReason() throws Exception {
    install(adapter("mini-max", false, "comfy endpoint is not configured"));
    mockMvc
        .perform(withPrincipal(get("/api/canvas/functions")))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.length()").value(1))
        .andExpect(jsonPath("$[0].name").value("mini-max"))
        .andExpect(jsonPath("$[0].available").value(false))
        .andExpect(jsonPath("$[0].unavailableReason").value("comfy endpoint is not configured"));
  }

  /**
   * 测试意图：验证 Canvas Function 统一使用 function-run 路径，POST 启动返回 202 Accepted，GET 查询与 POST 取消返回 200
   * OK，且字段脱敏。
   */
  @Test
  void startGetCancelExposeOnlyPublicRunFields() throws Exception {
    CanvasFunctionRun run = run(CanvasFunctionRunStatus.READY, "QUEUED");
    CanvasFunctionVersion version = expectedVersion();
    when(runtimeService.start(CANVAS, NODE, "request-1", version, PRINCIPAL)).thenReturn(run);
    when(runtimeService.get(CANVAS, NODE)).thenReturn(run);
    when(runtimeService.cancel(CANVAS, NODE, "request-1", PRINCIPAL))
        .thenReturn(run(CanvasFunctionRunStatus.CANCELLED, "CANCELLED"));

    mockMvc
        .perform(start("request-1"))
        .andExpect(status().isAccepted())
        .andExpect(jsonPath("$.status").value("READY"))
        .andExpect(jsonPath("$.stage").value("QUEUED"))
        .andExpect(jsonPath("$.stateJson").doesNotExist());
    mockMvc
        .perform(withPrincipal(get(RUN_PATH)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.requestId").value(REQUEST.toString()));
    verify(chatSpaceAccess).visiblePlacement(PRINCIPAL.userId(), ItemKind.CANVAS, CANVAS);
    verify(runtimeService).get(CANVAS, NODE);
    mockMvc
        .perform(
            withPrincipal(post(RUN_PATH + "/cancel"))
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"requestId\":\"request-1\"}"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("CANCELLED"));
    verify(runtimeService).start(CANVAS, NODE, "request-1", version, PRINCIPAL);
    verify(runtimeService).cancel(CANVAS, NODE, "request-1", PRINCIPAL);
  }

  /** 测试意图：UNKNOWN 只能由人工核查解除，resume 让 Run 回到 READY 且核查事实原样传给应用服务。 */
  @Test
  void resolveUnknownWithResumeReturnsSchedulableRun() throws Exception {
    when(runtimeService.resolve(
            CANVAS,
            NODE,
            "request-1",
            CanvasFunctionUnknownResolution.RESUME,
            VERIFICATION,
            PRINCIPAL))
        .thenReturn(run(CanvasFunctionRunStatus.READY, "SUBMITTED"));

    mockMvc
        .perform(resolve("RESUME"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("READY"))
        .andExpect(jsonPath("$.stage").value("SUBMITTED"));
    verify(runtimeService)
        .resolve(
            CANVAS,
            NODE,
            "request-1",
            CanvasFunctionUnknownResolution.RESUME,
            VERIFICATION,
            PRINCIPAL);
  }

  /** 测试意图：人工核查也可以确认失败或取消，两种终态都原样回传应用服务结果。 */
  @Test
  void resolveUnknownWithTerminalResolutionsReturnsTerminalRun() throws Exception {
    when(runtimeService.resolve(
            CANVAS,
            NODE,
            "request-1",
            CanvasFunctionUnknownResolution.FAILED,
            VERIFICATION,
            PRINCIPAL))
        .thenReturn(run(CanvasFunctionRunStatus.FAILED, "FAILED"));
    when(runtimeService.resolve(
            CANVAS,
            NODE,
            "request-1",
            CanvasFunctionUnknownResolution.CANCELLED,
            VERIFICATION,
            PRINCIPAL))
        .thenReturn(run(CanvasFunctionRunStatus.CANCELLED, "CANCELLED"));

    mockMvc
        .perform(resolve("FAILED"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("FAILED"));
    mockMvc
        .perform(resolve("CANCELLED"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("CANCELLED"));
  }

  /** 测试意图：非法 resolution 与缺失必填核查事实都在边界处被拒绝，不会触达应用服务。 */
  @Test
  void rejectsInvalidResolutionAndBlankVerification() throws Exception {
    mockMvc.perform(resolve("resume")).andExpect(status().isBadRequest());
    verify(runtimeService, never()).resolve(any(), any(), any(), any(), any(), any());

    // 缺失与纯空白核查事实由应用服务拒绝，统一映射为 400 BadRequest。
    when(runtimeService.resolve(any(), any(), anyString(), any(), any(), any()))
        .thenThrow(DomainException.validation("verification", "verification must not be blank"));
    mockMvc
        .perform(
            withPrincipal(post(RUN_PATH + "/resolve"))
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"requestId\":\"request-1\",\"resolution\":\"RESUME\"}"))
        .andExpect(status().isBadRequest());
    mockMvc
        .perform(
            withPrincipal(post(RUN_PATH + "/resolve"))
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    "{\"requestId\":\"request-1\",\"resolution\":\"RESUME\",\"verification\":\" \"}"))
        .andExpect(status().isBadRequest());
  }

  /** 测试意图：resolve 请求体同样严格，未知字段不会被静默忽略。 */
  @Test
  void rejectsUnknownResolveFields() throws Exception {
    mockMvc
        .perform(
            withPrincipal(post(RUN_PATH + "/resolve"))
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    "{\"requestId\":\"request-1\",\"resolution\":\"RESUME\",\"verification\":\"v\","
                        + "\"extra\":true}"))
        .andExpect(status().isBadRequest());
    verify(runtimeService, never()).resolve(any(), any(), any(), any(), any(), any());
  }

  /** 测试意图：function-run 严格校验 UUID 格式与非重复请求体，未知字段不会被静默忽略。 */
  @Test
  void rejectsUnknownDuplicateAndNonCanonicalIds() throws Exception {
    mockMvc
        .perform(
            withPrincipal(post(RUN_PATH))
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"requestId\":\"r\",\"extra\":true}"))
        .andExpect(status().isBadRequest());
    mockMvc
        .perform(
            withPrincipal(post(RUN_PATH))
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"requestId\":\"r\",\"requestId\":\"r\"}"))
        .andExpect(status().isBadRequest());
    mockMvc
        .perform(
            post("/api/canvas/canvases/not-a-uuid/nodes/" + NODE + "/function-run")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    "{\"requestId\":\"r\",\"expectedVersion\":{"
                        + "\"definitionFingerprint\":\""
                        + expectedVersion().definitionFingerprint()
                        + "\"}}"))
        .andExpect(status().isBadRequest());
    // expectedVersion 内部的未知字段同样被拒绝，不能静默忽略。
    mockMvc
        .perform(
            withPrincipal(post(RUN_PATH))
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    "{\"requestId\":\"r\",\"expectedVersion\":{"
                        + "\"definitionFingerprint\":\""
                        + expectedVersion().definitionFingerprint()
                        + "\",\"extra\":true}}"))
        .andExpect(status().isBadRequest());
  }

  /** 测试意图：业务异常精准映射为 404 NotFound 与 409 Conflict 状态码，UNKNOWN 未核查前不可再启动或取消。 */
  @Test
  void mapsNotFoundAndConflictPrecisely() throws Exception {
    when(runtimeService.get(any(), any()))
        .thenThrow(DomainException.notFound("canvas_function_run", "missing"));
    when(runtimeService.start(any(), any(), anyString(), any(), any()))
        .thenThrow(DomainException.conflict("FUNCTION_RUN_CONFLICT", "running"));
    when(runtimeService.cancel(any(), any(), anyString(), any()))
        .thenThrow(
            DomainException.conflict(
                "FUNCTION_RUN_CONFLICT", "UNKNOWN FunctionRun must be resolved, not cancelled"));
    when(runtimeService.resolve(any(), any(), anyString(), any(), any(), any()))
        .thenThrow(
            DomainException.conflict("FUNCTION_RUN_CONFLICT", "only an UNKNOWN FunctionRun"));

    mockMvc.perform(withPrincipal(get(RUN_PATH))).andExpect(status().isNotFound());
    mockMvc
        .perform(start("r"))
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.code").value("conflict"))
        .andExpect(jsonPath("$.reason").value("FUNCTION_RUN_CONFLICT"));
    mockMvc
        .perform(
            withPrincipal(post(RUN_PATH + "/cancel"))
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"requestId\":\"r\"}"))
        .andExpect(status().isConflict());
    mockMvc.perform(resolve("RESUME")).andExpect(status().isConflict());
  }

  private static MockHttpServletRequestBuilder withPrincipal(
      MockHttpServletRequestBuilder request) {
    return request.requestAttr(StudioBrowserSession.PRINCIPAL_ATTRIBUTE, PRINCIPAL);
  }

  private MockHttpServletRequestBuilder start(String requestId) {
    return withPrincipal(post(RUN_PATH))
        .contentType(MediaType.APPLICATION_JSON)
        .content(
            "{\"requestId\":\""
                + requestId
                + "\",\"expectedVersion\":{\"definitionFingerprint\":\""
                + expectedVersion().definitionFingerprint()
                + "\"}}");
  }

  private static MockHttpServletRequestBuilder resolve(String resolution) {
    return withPrincipal(post(RUN_PATH + "/resolve"))
        .contentType(MediaType.APPLICATION_JSON)
        .content(
            "{\"requestId\":\"request-1\",\"resolution\":\""
                + resolution
                + "\",\"verification\":\""
                + VERIFICATION
                + "\"}");
  }

  private static CanvasFunctionRun run(CanvasFunctionRunStatus status, String stage) {
    return new CanvasFunctionRun(
        NODE,
        REQUEST,
        PRINCIPAL.userId(),
        status,
        status == CanvasFunctionRunStatus.READY ? 0 : 1,
        stage,
        "{\"stage\":\"" + stage + "\",\"secret\":\"hidden\"}",
        status == CanvasFunctionRunStatus.FAILED || status == CanvasFunctionRunStatus.UNKNOWN
            ? "external task failed"
            : null,
        NOW,
        NOW);
  }

  /** 严格 JSON object schema：显式声明 prompt 字符串属性与 additionalProperties=false。 */
  private static CanvasJson.JsonObject argsSchema() {
    return new CanvasJson.JsonObject(
        Map.of(
            "type",
            new CanvasJson.JsonText("object"),
            "properties",
            new CanvasJson.JsonObject(
                Map.of(
                    "prompt",
                    new CanvasJson.JsonObject(Map.of("type", new CanvasJson.JsonText("string"))))),
            "required",
            new CanvasJson.JsonArray(List.of(new CanvasJson.JsonText("prompt"))),
            "additionalProperties",
            new CanvasJson.JsonBool(false)));
  }

  /** 「客户端看到的版本」由同一函数定义确定性构造。 */
  private static CanvasFunctionVersion expectedVersion() {
    CanvasFunctionDefinition definition = adapter("fake-image", true, null).functions().get(0);
    return new CanvasFunctionVersion(CanvasFunctionCatalog.definitionFingerprint(definition));
  }

  /** 以函数名声明能力的适配器；执行细节与本测试无关。 */
  private static CanvasFunctionAdapter adapter(
      String name, boolean enabled, String unavailableReason) {
    CanvasFunctionDefinition definition =
        new CanvasFunctionDefinition(
            name,
            "Fake Image",
            argsSchema(),
            List.of(new CanvasFunctionOutputSpec(CanvasResourceKind.IMAGE, null)),
            new CanvasFunctionReferencePolicy(Set.of(CanvasResourceKind.IMAGE), 12, Map.of()));
    return new CanvasFunctionAdapter() {
      @Override
      public List<CanvasFunctionDefinition> functions() {
        return List.of(definition);
      }

      @Override
      public boolean enabled() {
        return enabled;
      }

      @Override
      public String unavailableReason() {
        return unavailableReason;
      }

      @Override
      public void preflight(CanvasFunctionFrozenRun run) {}

      @Override
      public void submit(CanvasFunctionExecutionContext context, CanvasFunctionFrozenRun run) {}

      @Override
      public List<UUID> execute(
          CanvasFunctionExecutionContext context, CanvasFunctionFrozenRun run) {
        throw new UnsupportedOperationException();
      }
    };
  }

  /** 单次目录读取的租用替身：记录 acquire 次数与仍未关闭的租用数。 */
  private static final class TestCatalogSource {

    private final AtomicInteger openLeases = new AtomicInteger();
    private final AtomicInteger acquireCalls = new AtomicInteger();
    private final PluginCanvasFunctionCatalogSource source;

    private TestCatalogSource(CanvasFunctionCatalog catalog) {
      source = mock(PluginCanvasFunctionCatalogSource.class);
      when(source.acquire(PRINCIPAL.userId()))
          .thenAnswer(
              invocation -> {
                acquireCalls.incrementAndGet();
                PluginCanvasFunctionCatalogSource.Lease lease =
                    mock(PluginCanvasFunctionCatalogSource.Lease.class);
                when(lease.catalog()).thenReturn(catalog);
                doAnswer(
                        ignored -> {
                          openLeases.decrementAndGet();
                          return null;
                        })
                    .when(lease)
                    .close();
                openLeases.incrementAndGet();
                return lease;
              });
    }

    private PluginCanvasFunctionCatalogSource source() {
      return source;
    }

    private int openLeases() {
      return openLeases.get();
    }

    private int acquireCalls() {
      return acquireCalls.get();
    }
  }
}
