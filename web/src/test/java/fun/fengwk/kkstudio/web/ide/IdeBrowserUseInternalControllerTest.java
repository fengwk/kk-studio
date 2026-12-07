package fun.fengwk.kkstudio.web.ide;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.ide.browser.ConnectionIdentity;
import fun.fengwk.kkstudio.ide.browser.IdeBrowserUse;
import fun.fengwk.kkstudio.ide.browser.IdeBrowserUseRegistry;
import fun.fengwk.kkstudio.ide.browser.IdeBrowserUseView;
import fun.fengwk.kkstudio.ide.browser.IdeOpenIntent;
import fun.fengwk.kkstudio.ide.cluster.IdeBrowserUseInternalController;
import fun.fengwk.kkstudio.ide.cluster.IdeBrowserUsePaths;
import fun.fengwk.kkstudio.platform.cluster.HmacClusterInternalAuthentication;
import fun.fengwk.kkstudio.platform.i18n.MessageService;
import fun.fengwk.kkstudio.web.advice.ProblemAdvice;

import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** 意图：内部 browser-use 查询先认证；POST 精确意图、GET 只返回当前已绑定证明，缺失为 404。 */
class IdeBrowserUseInternalControllerTest {

  private static final UUID NODE = UUID.fromString("bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb");
  private static final UUID OTHER_NODE = UUID.fromString("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa");
  private static final UUID CONNECTION = UUID.fromString("cccccccc-cccc-cccc-cccc-cccccccccccc");
  private static final UUID BROWSER_SESSION =
      UUID.fromString("11111111-1111-1111-1111-111111111111");
  private static final EnvironmentId ENVIRONMENT =
      EnvironmentId.parse("22222222-2222-2222-2222-222222222222");
  private static final UUID VIEW = UUID.fromString("33333333-3333-3333-3333-333333333333");
  private static final UUID BOUND_VIEW = UUID.fromString("55555555-5555-5555-5555-555555555555");
  private static final UUID CLAIM = UUID.fromString("44444444-4444-4444-4444-444444444444");
  private static final UUID USER = UUID.fromString("88888888-8888-8888-8888-888888888888");
  private static final String SECRET = "test-cluster-secret-0123456789abcdef";

  private HmacClusterInternalAuthentication authentication;
  private IdeBrowserUseRegistry registry;
  private MockMvc mockMvc;

  @BeforeEach
  void setUp() {
    authentication =
        new HmacClusterInternalAuthentication(
            SECRET, NODE, Clock.systemUTC(), Duration.ofSeconds(30), 1024);
    registry = new IdeBrowserUseRegistry((environmentId, identity) -> {});
    mockMvc =
        MockMvcBuilders.standaloneSetup(
                new IdeBrowserUseInternalController(authentication, registry))
            .setControllerAdvice(new ProblemAdvice(new MessageService()))
            .build();
  }

  @Test
  void exactIntentPostRequiresAuthenticationBeforeReadingTheBody() throws Exception {
    mockMvc
        .perform(
            post(IdeBrowserUsePaths.INTERNAL_PATH)
                .contentType(MediaType.APPLICATION_JSON)
                .content(intentBody()))
        .andExpect(status().isUnauthorized())
        .andExpect(jsonPath("$.code").value("unauthorized"));
  }

  @Test
  void exactIntentPostMatchesOnlyTheSameLiveDocumentAndClaim() throws Exception {
    long generation = registerUsage(1, intent());
    String path = IdeBrowserUsePaths.intentPath();

    mockMvc
        .perform(
            post(path)
                .headers(headers(authentication.sign("POST", path, NODE)))
                .contentType(MediaType.APPLICATION_JSON)
                .content(intentBody()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.matched").value(true));

    mockMvc
        .perform(
            post(path)
                .headers(headers(authentication.sign("POST", path, NODE)))
                .contentType(MediaType.APPLICATION_JSON)
                .content(intentBody().replace(CLAIM.toString(), UUID.randomUUID().toString())))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.matched").value(false));

    registry.unregister(identity(), generation);
    mockMvc
        .perform(
            post(path)
                .headers(headers(authentication.sign("POST", path, NODE)))
                .contentType(MediaType.APPLICATION_JSON)
                .content(intentBody()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.matched").value(false));
  }

  @Test
  void activeBoundProofsGetReturnsOnlyBoundViews() throws Exception {
    registerUsage(
        1, intent(), new IdeBrowserUseView(ENVIRONMENT, BOUND_VIEW, UUID.randomUUID(), 9L));
    String path = IdeBrowserUsePaths.activeProofsPath(identity(), BROWSER_SESSION);

    mockMvc
        .perform(get(path).headers(headers(authentication.sign("GET", path, NODE))))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.eventNodeId").value(NODE.toString()))
        .andExpect(jsonPath("$.connectionId").value(CONNECTION.toString()))
        .andExpect(jsonPath("$.browserSessionId").value(BROWSER_SESSION.toString()))
        .andExpect(jsonPath("$.userId").value(USER.toString()))
        .andExpect(jsonPath("$.revision").value("1"))
        .andExpect(jsonPath("$.views.length()").value(1))
        .andExpect(jsonPath("$.views[0].viewId").value(BOUND_VIEW.toString()))
        .andExpect(jsonPath("$.views[0].bindingEpoch").value("9"));
  }

  @Test
  void unboundIntentHasNoActiveProofsAndUnboundGetIs404() throws Exception {
    registerUsage(1, intent());
    String path = IdeBrowserUsePaths.activeProofsPath(identity(), BROWSER_SESSION);

    mockMvc
        .perform(get(path).headers(headers(authentication.sign("GET", path, NODE))))
        .andExpect(status().isNotFound());
  }

  @Test
  void duplicateOrUnknownQueryParametersAreRejected() throws Exception {
    registerUsage(1, new IdeBrowserUseView(ENVIRONMENT, BOUND_VIEW, UUID.randomUUID(), 9L));
    String base = IdeBrowserUsePaths.activeProofsPath(identity(), BROWSER_SESSION);
    String duplicate = base.replace("&connectionId=", "&eventNodeId=" + NODE + "&connectionId=");
    for (String path : List.of(duplicate, base + "&extra=true")) {
      mockMvc
          .perform(get(path).headers(headers(authentication.sign("GET", path, NODE))))
          .andExpect(status().isBadRequest())
          .andExpect(jsonPath("$.code").value("validation"))
          .andExpect(jsonPath("$.detail").value("browser-use query is invalid"));
    }
  }

  @Test
  void postRejectsQueryParametersAndTrailingBodyTokens() throws Exception {
    registerUsage(1, intent());
    String path = IdeBrowserUsePaths.INTERNAL_PATH + "?extra=true";
    mockMvc
        .perform(
            post(path)
                .headers(headers(authentication.sign("POST", path, NODE)))
                .contentType(MediaType.APPLICATION_JSON)
                .content(intentBody()))
        .andExpect(status().isBadRequest());

    mockMvc
        .perform(
            post(IdeBrowserUsePaths.INTERNAL_PATH)
                .headers(
                    headers(authentication.sign("POST", IdeBrowserUsePaths.INTERNAL_PATH, NODE)))
                .contentType(MediaType.APPLICATION_JSON)
                .content(intentBody() + " trailing"))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.code").value("validation"));
  }

  @Test
  void wrongTargetAndUnknownFieldsAreRejected() throws Exception {
    String path = IdeBrowserUsePaths.intentPath();
    mockMvc
        .perform(
            post(path)
                .headers(headers(authentication.sign("POST", path, OTHER_NODE)))
                .contentType(MediaType.APPLICATION_JSON)
                .content(intentBody()))
        .andExpect(status().isUnauthorized());

    registerUsage(1, intent());
    mockMvc
        .perform(
            post(path)
                .headers(headers(authentication.sign("POST", path, NODE)))
                .contentType(MediaType.APPLICATION_JSON)
                .content(intentBody().replace("}", ",\"extra\":true}")))
        .andExpect(status().isBadRequest());
  }

  @Test
  void unauthenticatedOversizedBodyIsRejectedWithoutParsing() throws Exception {
    mockMvc
        .perform(
            post(IdeBrowserUsePaths.INTERNAL_PATH)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"pad\":\"" + "a".repeat(IdeBrowserUsePaths.MAX_BODY_BYTES + 1) + "\"}"))
        .andExpect(status().isUnauthorized())
        .andExpect(jsonPath("$.code").value("unauthorized"));
  }

  /** 认证通过后超限的请求体仍按内部信封返回 413，不与认证失败混用状态或格式。 */
  @Test
  void authenticatedOversizedBodyIsRejectedWithPayloadTooLarge() throws Exception {
    String path = IdeBrowserUsePaths.intentPath();

    mockMvc
        .perform(
            post(path)
                .headers(headers(authentication.sign("POST", path, NODE)))
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"pad\":\"" + "a".repeat(IdeBrowserUsePaths.MAX_BODY_BYTES + 1) + "\"}"))
        .andExpect(status().isPayloadTooLarge())
        .andExpect(jsonPath("$.code").value("validation"))
        .andExpect(jsonPath("$.detail").value("browser-use request body is too large"));
  }

  /** 签名和严格解码通过后才允许裁决；无凭据必须是明确冲突，不是 200 空响应。 */
  @Test
  void openAdmissionRequiresAuthenticatedExactPendingAndReturnsFirstThenReplay() throws Exception {
    long generation = registerUsage(7, intent());
    String path = IdeBrowserUsePaths.OPEN_ADMISSION_PATH;
    String body = openBody();
    mockMvc.perform(post(path).content(body)).andExpect(status().isUnauthorized());
    mockMvc
        .perform(
            post(path)
                .headers(headers(authentication.sign("POST", path, OTHER_NODE)))
                .content(body))
        .andExpect(status().isUnauthorized());
    openPost(path, body.replace(USER.toString(), OTHER_NODE.toString()))
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.reason").value("STALE_BINDING"));
    openPost(path, body)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.decision").value("FIRST"))
        .andExpect(jsonPath("$.daemonInstanceId").value(OTHER_NODE.toString()));
    openPost(path, body)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.decision").value("REPLAY"))
        .andExpect(jsonPath("$.daemonInstanceId").value(OTHER_NODE.toString()));
    registry.unregister(identity(), generation);
    openPost(path, body)
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.code").value("conflict"))
        .andExpect(jsonPath("$.reason").value("STALE_BINDING"));
  }

  /** 错误 JSON 和超限请求不进入 registry，也不能消费待办许可。 */
  @Test
  void openAdmissionRejectsInvalidFieldSetsTypesAndBodyLimitsBeforeItConsumesFirst()
      throws Exception {
    registerUsage(7, intent());
    String path = IdeBrowserUsePaths.OPEN_ADMISSION_PATH;
    String body = openBody();
    for (String invalid :
        List.of(
            "null",
            body + " {}",
            body.replace("\"create\"", "true"),
            body.replace("\"7\"", "7"),
            body.replace("\"7\"", "\"07\""),
            body.replace("}", ",\"action\":\"create\"}"),
            body.replace("}", ",\"expectedBindingEpoch\":\"7\"}"),
            body.replace("}", ",\"directory\":true}"),
            body.replace("}", ",\"directory\":\"" + "a".repeat(4097) + "\"}"))) {
      openPost(path, invalid).andExpect(status().isBadRequest());
    }
    openPost(path + "?extra=true", body).andExpect(status().isBadRequest());
    String oversized = " ".repeat(IdeBrowserUsePaths.MAX_OPEN_ADMISSION_BODY_BYTES + 1);
    mockMvc.perform(post(path).content(oversized)).andExpect(status().isUnauthorized());
    openPost(path, oversized).andExpect(status().isPayloadTooLarge());
    openPost(path, body)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.decision").value("FIRST"));
  }

  private ResultActions openPost(String path, String body) throws Exception {
    return mockMvc.perform(
        post(path)
            .headers(headers(authentication.sign("POST", path, NODE)))
            .contentType(MediaType.APPLICATION_JSON)
            .content(body));
  }

  private String openBody() {
    return intentBody()
        .strip()
        .replace(
            "}",
            ",\"action\":\"create\",\"intentRevision\":\"7\",\"candidateDaemonInstanceId\":\""
                + OTHER_NODE
                + "\"}");
  }

  private long registerUsage(long revision, IdeBrowserUseView... views) {
    long generation = registry.register(identity(), USER);
    registry.accept(
        identity(), generation, new IdeBrowserUse(BROWSER_SESSION, revision, List.of(views)));
    return generation;
  }

  private String intentBody() {
    return """
        {"eventNodeId":"%s","connectionId":"%s","browserSessionId":"%s","environmentId":"%s",
         "viewId":"%s","claimId":"%s","userId":"%s"}
        """
        .formatted(NODE, CONNECTION, BROWSER_SESSION, ENVIRONMENT, VIEW, CLAIM, USER);
  }

  private static IdeBrowserUseView intent() {
    return new IdeBrowserUseView(ENVIRONMENT, VIEW, CLAIM, null, new IdeOpenIntent.Create(null));
  }

  private static ConnectionIdentity identity() {
    return new ConnectionIdentity(NODE, CONNECTION);
  }

  private static HttpHeaders headers(Map<String, String> values) {
    HttpHeaders headers = new HttpHeaders();
    values.forEach(headers::add);
    return headers;
  }
}
