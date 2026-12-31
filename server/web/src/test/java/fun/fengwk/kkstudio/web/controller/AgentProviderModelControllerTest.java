package fun.fengwk.kkstudio.web.controller;

import static fun.fengwk.kkstudio.web.WebTestIds.nextId;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.web.util.UriUtils;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import fun.fengwk.kkstudio.harness.model.ModelInputModality;
import fun.fengwk.kkstudio.harness.model.cache.PromptCacheRetention;
import fun.fengwk.kkstudio.harness.model.provider.ProviderType;
import fun.fengwk.kkstudio.platform.account.StudioAccountService;
import fun.fengwk.kkstudio.platform.account.role.StudioRole;
import fun.fengwk.kkstudio.platform.catalog.dto.AgentCreateDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.AgentUpdateDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.ModelAbilitiesDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.ModelConfigDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.ModelGroupConfigDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.ModelGroupCreateDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.ModelGroupMemberDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.ModelLimitDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.ModelPricingDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.ModelRateSetDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.ModelVariantDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.ProviderCreateDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.ProviderUpdateDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.SingleModelCreateDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.SingleModelUpdateDTO;
import fun.fengwk.kkstudio.platform.secret.SecretUpdate;
import fun.fengwk.kkstudio.web.WebPostgresTestSupport;

import java.io.OutputStream;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

/** Provider、Model、Agent Catalog Controller 的 HTTP 契约。 */
@AutoConfigureMockMvc
public class AgentProviderModelControllerTest extends WebPostgresTestSupport {

  /** 用于证明 wire modelId 与逻辑 name 相互独立的固定值。 */
  private static final String WIRE_MODEL_ID = "wire-model-id";

  @Autowired private MockMvc mockMvc;
  @Autowired private ObjectMapper objectMapper;
  @Autowired private JdbcClient jdbc;
  @Autowired private StudioAccountService accounts;

  /** 远端模型发现：成功返回排序 id，缺少 baseUrl 为 400，上游非 2xx 为 502。 */
  @Test
  public void shouldListProviderRemoteModels() throws Exception {
    String originalAllowedDestinations = allowedPrivateDestinations();
    HttpServer upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    AtomicInteger upstreamStatus = new AtomicInteger(200);
    upstream.createContext(
        "/v1/models",
        exchange -> {
          byte[] body =
              "{\"data\":[{\"id\":\"m-b\"},{\"id\":\"m-a\"}]}".getBytes(StandardCharsets.UTF_8);
          exchange.sendResponseHeaders(upstreamStatus.get(), body.length);
          try (OutputStream out = exchange.getResponseBody()) {
            out.write(body);
          }
        });
    upstream.start();
    try {
      setAllowedPrivateDestinations("127.0.0.1");
      String suffix = Long.toString(System.nanoTime());
      String reachable = "remote-" + suffix;
      createProvider(reachable, "http://127.0.0.1:" + upstream.getAddress().getPort() + "/v1");
      mockMvc
          .perform(get("/api/platform/providers/{name}/remote-models", reachable))
          .andExpect(status().isOk())
          .andExpect(jsonPath("$[0]").value("m-a"))
          .andExpect(jsonPath("$[1]").value("m-b"));

      upstreamStatus.set(401);
      mockMvc
          .perform(get("/api/platform/providers/{name}/remote-models", reachable))
          .andExpect(status().isBadGateway())
          .andExpect(jsonPath("$.code").value("upstream_failed"));

      String noBaseUrl = "remote-nourl-" + suffix;
      createProvider(noBaseUrl, null);
      mockMvc
          .perform(get("/api/platform/providers/{name}/remote-models", noBaseUrl))
          .andExpect(status().isBadRequest())
          .andExpect(jsonPath("$.code").value("validation"));
    } finally {
      upstream.stop(0);
      setAllowedPrivateDestinations(originalAllowedDestinations);
    }
  }

  private String allowedPrivateDestinations() throws Exception {
    MvcResult result =
        mockMvc.perform(get("/api/platform/settings")).andExpect(status().isOk()).andReturn();
    JsonNode settings = objectMapper.readTree(result.getResponse().getContentAsString());
    return settings.path("backendNetwork").path("allowedPrivateDestinations").asText();
  }

  private void setAllowedPrivateDestinations(String destinations) throws Exception {
    MvcResult settingsResult =
        mockMvc.perform(get("/api/platform/settings")).andExpect(status().isOk()).andReturn();
    ObjectNode settings =
        (ObjectNode) objectMapper.readTree(settingsResult.getResponse().getContentAsString());
    String version = settings.path("version").asText();
    settings.remove(List.of("version", "createdAt", "updatedAt"));
    settings.put("expectedVersion", version);
    settings.withObject("backendNetwork").put("allowedPrivateDestinations", destinations);
    mockMvc
        .perform(
            put("/api/platform/settings")
                .contentType(MediaType.APPLICATION_JSON)
                .content(settings.toString()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.backendNetwork.allowedPrivateDestinations").value(destinations));
  }

  private void createProvider(String name, String baseUrl) throws Exception {
    ObjectNode body = objectMapper.createObjectNode();
    body.put("name", name);
    body.put("providerType", "openai");
    body.set("credential", objectMapper.valueToTree(Map.of("operation", "SET", "value", "k")));
    if (baseUrl != null) {
      body.put("baseUrl", baseUrl);
    }
    mockMvc
        .perform(
            post("/api/platform/providers")
                .contentType(MediaType.APPLICATION_JSON)
                .content(body.toString()))
        .andExpect(status().isCreated());
  }

  /** Provider HTTP 输出在未配置与显式默认值下保持一致：超时回填默认值，重试覆盖保留 null 与空数组区别。 */
  @Test
  public void providerResponseFillsDefaultTimeoutsAndKeepsRetryOverrideShape() throws Exception {
    String suffix = Long.toString(System.nanoTime());
    String defaulted = "provider-defaults-" + suffix;
    ObjectNode defaultedBody = objectMapper.createObjectNode();
    defaultedBody.put("name", defaulted);
    defaultedBody.put("providerType", "openai");
    mockMvc
        .perform(
            post("/api/platform/providers")
                .contentType(MediaType.APPLICATION_JSON)
                .content(defaultedBody.toString()))
        .andExpect(status().isCreated())
        .andExpect(jsonPath("$.modelCallTimeoutMillis").value("1800000"))
        .andExpect(jsonPath("$.modelCallIdleTimeoutMillis").value("120000"))
        .andExpect(jsonPath("$.modelHttpRetryStatusCodes").value(nullValue()));

    String explicit = "provider-explicit-" + suffix;
    ObjectNode explicitBody = objectMapper.createObjectNode();
    explicitBody.put("name", explicit);
    explicitBody.put("providerType", "openai");
    explicitBody.put("modelCallTimeoutMillis", "1800000");
    explicitBody.put("modelCallIdleTimeoutMillis", "120000");
    explicitBody.putArray("modelHttpRetryStatusCodes");
    mockMvc
        .perform(
            post("/api/platform/providers")
                .contentType(MediaType.APPLICATION_JSON)
                .content(explicitBody.toString()))
        .andExpect(status().isCreated())
        .andExpect(jsonPath("$.modelCallTimeoutMillis").value("1800000"))
        .andExpect(jsonPath("$.modelCallIdleTimeoutMillis").value("120000"))
        .andExpect(jsonPath("$.modelHttpRetryStatusCodes").isEmpty());
  }

  @Test
  public void shouldUseCatalogIdsAndEnforceCatalogGuards() throws Exception {
    String suffix = Long.toString(System.nanoTime());
    String providerName = "provider-" + suffix;
    String modelName = "vendor/model with space-" + suffix;
    String agentName = "agent-" + suffix;

    ProviderCreateDTO provider = new ProviderCreateDTO();
    provider.setName(providerName);
    provider.setDescription("provider description");
    provider.setProviderType(ProviderType.OPENAI);
    provider.setCredential(new SecretUpdate(SecretUpdate.Operation.SET, "secret-value"));
    provider.setModelCallTimeoutMillis(120_000L);
    provider.setModelCallIdleTimeoutMillis(3_000L);
    ObjectNode providerBody = objectMapper.valueToTree(provider);
    providerBody.put("modelCallTimeoutMillis", provider.getModelCallTimeoutMillis().toString());
    providerBody.put(
        "modelCallIdleTimeoutMillis", provider.getModelCallIdleTimeoutMillis().toString());
    JsonNode providerData =
        data(
            mockMvc
                .perform(
                    post("/api/platform/providers")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(providerBody.toString()))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.name").value(providerName))
                .andExpect(jsonPath("$.credential.configured").value(true))
                .andExpect(jsonPath("$.configured").doesNotExist())
                .andExpect(jsonPath("$.version").value("0"))
                .andReturn());
    assertEquals(providerName, providerData.path("name").asText());
    Long providerId = Long.valueOf(providerData.path("id").asText());
    assertEquals(true, providerData.path("credential").path("configured").asBoolean());

    ProviderCreateDTO duplicateProvider = new ProviderCreateDTO();
    duplicateProvider.setName(providerName);
    duplicateProvider.setProviderType(ProviderType.OPENAI);
    mockMvc
        .perform(
            post("/api/platform/providers")
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(duplicateProvider)))
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.code").value("duplicate"))
        .andExpect(jsonPath("$.errors.resource").doesNotExist());

    SingleModelCreateDTO model = new SingleModelCreateDTO();
    model.setProviderName(providerName);
    model.setName(modelName);
    configureExecutableModel(model);
    // 其余字段合法时缺少联合判别字段 type 必须失败，不能由 fixture 掩盖必填字段契约。
    ObjectNode missingKind = objectMapper.valueToTree(model);
    missingKind.remove("type");
    mockMvc
        .perform(
            post("/api/platform/models")
                .contentType(MediaType.APPLICATION_JSON)
                .content(missingKind.toString()))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.code").value("validation"));
    JsonNode modelData =
        data(
            mockMvc
                .perform(
                    post("/api/platform/models")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(model)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.providerName").value(providerName))
                .andExpect(jsonPath("$.name").value(modelName))
                .andExpect(jsonPath("$.id").isNotEmpty())
                .andExpect(jsonPath("$.modelId").value(WIRE_MODEL_ID))
                .andExpect(jsonPath("$.version").value("0"))
                .andReturn());
    assertEquals(providerName, modelData.path("providerName").asText());
    assertEquals(modelName, modelData.path("name").asText());
    assertEquals(WIRE_MODEL_ID, modelData.path("modelId").asText());
    Long modelId = Long.valueOf(modelData.path("id").asText());

    AgentCreateDTO agent = new AgentCreateDTO();
    agent.setName(agentName);
    agent.setDriver("builtin");
    agent.setDefaultModelId(modelId);
    agent.setVariant("default");
    JsonNode agentData =
        data(
            mockMvc
                .perform(
                    post("/api/platform/agents")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(agent)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.name").value(agentName))
                .andExpect(jsonPath("$.driver").value("builtin"))
                .andExpect(jsonPath("$.defaultModelId").value(modelId.toString()))
                .andExpect(jsonPath("$.variant").value("default"))
                .andExpect(jsonPath("$.tools").isEmpty())
                .andExpect(jsonPath("$.cliPermissions[0]").value("READ"))
                .andExpect(jsonPath("$.subagentIds").isEmpty())
                .andExpect(jsonPath("$.version").value("0"))
                .andReturn());
    assertEquals(agentName, agentData.path("name").asText());
    Long agentId = Long.valueOf(agentData.path("id").asText());
    assertEquals(modelId.toString(), agentData.path("defaultModelId").asText());

    JsonNode providerPage =
        data(
            mockMvc.perform(get("/api/platform/providers")).andExpect(status().isOk()).andReturn());
    JsonNode listedProvider = findResult(providerPage, providerName);
    assertEquals(providerId.toString(), listedProvider.path("id").asText());
    // 凭据只以 SecretConfiguredDTO 形式回读，绝不回显值。
    assertTrue(listedProvider.path("credential").path("configured").asBoolean());
    assertFalse(listedProvider.has("configured"));

    JsonNode modelPage =
        data(mockMvc.perform(get("/api/platform/models")).andExpect(status().isOk()).andReturn());
    JsonNode listedModel = findResult(modelPage, modelName);
    assertEquals(providerName, listedModel.path("providerName").asText());
    assertEquals(WIRE_MODEL_ID, listedModel.path("modelId").asText());
    assertEquals(modelId.toString(), listedModel.path("id").asText());

    JsonNode agentPage =
        data(mockMvc.perform(get("/api/platform/agents")).andExpect(status().isOk()).andReturn());
    JsonNode listedAgent = findAgent(agentPage, agentName);
    assertEquals(modelId.toString(), listedAgent.path("defaultModelId").asText());
    assertEquals(agentId.toString(), listedAgent.path("id").asText());

    ProviderUpdateDTO providerUpdate = new ProviderUpdateDTO();
    providerUpdate.setDescription("updated provider");
    providerUpdate.setCredential(SecretUpdate.keep());
    providerUpdate.setModelCallTimeoutMillis(1_800_000L);
    providerUpdate.setModelCallIdleTimeoutMillis(120_000L);
    providerUpdate.setExpectedVersion(0L);
    ObjectNode providerUpdateBody = objectMapper.valueToTree(providerUpdate);
    providerUpdateBody.put("name", "renamed-" + providerName);
    mockMvc
        .perform(
            put("/api/platform/providers/{name}", providerName)
                .contentType(MediaType.APPLICATION_JSON)
                .content(providerUpdateBody.toString()))
        .andExpect(status().isBadRequest());
    JsonNode updatedProvider =
        data(
            mockMvc
                .perform(
                    put("/api/platform/providers/{name}", providerName)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(providerUpdate)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.name").value(providerName))
                .andExpect(jsonPath("$.description").value("updated provider"))
                .andExpect(jsonPath("$.id").value(providerId.toString()))
                .andExpect(jsonPath("$.credential.configured").value(true))
                .andExpect(jsonPath("$.version").value("1"))
                .andReturn());
    assertEquals(providerName, updatedProvider.path("name").asText());
    assertEquals(providerId.toString(), updatedProvider.path("id").asText());
    assertTrue(updatedProvider.path("credential").path("configured").asBoolean());

    providerUpdate.setExpectedVersion(0L);
    mockMvc
        .perform(
            put("/api/platform/providers/{name}", providerName)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(providerUpdate)))
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.code").value("version_conflict"))
        .andExpect(jsonPath("$.errors.resource").doesNotExist())
        .andExpect(jsonPath("$.errors.expectedVersion").value("0"))
        .andExpect(jsonPath("$.errors.actualVersion").value("1"));

    SingleModelUpdateDTO modelUpdate = new SingleModelUpdateDTO();
    modelUpdate.setProviderName(providerName);
    modelUpdate.setName(modelName);
    modelUpdate.setModelId(WIRE_MODEL_ID);
    modelUpdate.setDescription("updated model");
    modelUpdate.setConfig(model.getConfig());
    modelUpdate.setExpectedVersion(0L);
    ObjectNode modelUpdateBody = objectMapper.valueToTree(modelUpdate);
    modelUpdateBody.put("unknownField", "1");
    // 全局模型 PUT 拒绝未知字段。
    mockMvc
        .perform(
            put(modelPath(modelName))
                .contentType(MediaType.APPLICATION_JSON)
                .content(modelUpdateBody.toString()))
        .andExpect(status().isBadRequest());
    // 测试意图：验证 PUT /api/platform/models/{*modelName} 使用 body 中的 expectedVersion CAS
    // 更新可变属性，返回 200 OK。
    JsonNode updatedModel =
        data(
            mockMvc
                .perform(
                    put(modelPath(modelName))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(modelUpdate)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.providerName").value(providerName))
                .andExpect(jsonPath("$.name").value(modelName))
                .andExpect(jsonPath("$.description").value("updated model"))
                .andExpect(jsonPath("$.id").value(modelId.toString()))
                .andExpect(jsonPath("$.modelId").value(WIRE_MODEL_ID))
                .andExpect(jsonPath("$.version").value("1"))
                .andReturn());
    assertEquals(providerName, updatedModel.path("providerName").asText());
    assertEquals(modelName, updatedModel.path("name").asText());
    assertEquals(WIRE_MODEL_ID, updatedModel.path("modelId").asText());
    assertEquals(modelId.toString(), updatedModel.path("id").asText());

    // 测试意图：验证 PUT /api/platform/models/{*modelName} 在 expectedVersion 过期时触发 CAS
    // 版本冲突，返回 409 Conflict。
    modelUpdate.setExpectedVersion(0L);
    mockMvc
        .perform(
            put(modelPath(modelName))
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(modelUpdate)))
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.code").value("version_conflict"))
        .andExpect(jsonPath("$.errors.resource").doesNotExist())
        .andExpect(jsonPath("$.errors.expectedVersion").value("0"))
        .andExpect(jsonPath("$.errors.actualVersion").value("1"));

    AgentUpdateDTO agentUpdate = new AgentUpdateDTO();
    agentUpdate.setDescription("updated agent");
    agentUpdate.setSystemPrompt("updated prompt");
    agentUpdate.setDriver("builtin");
    agentUpdate.setDefaultModelId(modelId);
    agentUpdate.setVariant("default");
    agentUpdate.setExpectedVersion(0L);
    ObjectNode agentUpdateBody = objectMapper.valueToTree(agentUpdate);
    agentUpdateBody.put("name", "renamed-" + agentName);
    mockMvc
        .perform(
            put("/api/platform/agents/{id}", agentIdForName(agentName))
                .contentType(MediaType.APPLICATION_JSON)
                .content(agentUpdateBody.toString()))
        .andExpect(status().isBadRequest());
    JsonNode updatedAgent =
        data(
            mockMvc
                .perform(
                    put("/api/platform/agents/{id}", agentIdForName(agentName))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(agentUpdate)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.name").value(agentName))
                .andExpect(jsonPath("$.driver").value("builtin"))
                .andExpect(jsonPath("$.defaultModelId").value(modelId.toString()))
                .andExpect(jsonPath("$.variant").value("default"))
                .andExpect(jsonPath("$.description").value("updated agent"))
                .andExpect(jsonPath("$.id").value(agentId.toString()))
                .andExpect(jsonPath("$.version").value("1"))
                .andReturn());
    assertEquals(agentName, updatedAgent.path("name").asText());
    assertEquals(modelId.toString(), updatedAgent.path("defaultModelId").asText());

    agentUpdate.setExpectedVersion(0L);
    mockMvc
        .perform(
            put("/api/platform/agents/{id}", agentIdForName(agentName))
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(agentUpdate)))
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.code").value("version_conflict"))
        .andExpect(jsonPath("$.errors.resource").doesNotExist())
        .andExpect(jsonPath("$.errors.expectedVersion").value("0"))
        .andExpect(jsonPath("$.errors.actualVersion").value("1"));

    mockMvc
        .perform(
            delete("/api/platform/providers/{name}", providerName).param("expectedVersion", "1"))
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.code").value("in_use"))
        .andExpect(jsonPath("$.errors.resource").doesNotExist());
    // 测试意图：验证 DELETE /api/platform/models/{*modelName}?expectedVersion=... 在被 Agent
    // 引用时拒绝删除，返回 409 Conflict。
    mockMvc
        .perform(delete(modelPath(modelName)).param("expectedVersion", "1"))
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.code").value("in_use"))
        .andExpect(jsonPath("$.errors.resource").doesNotExist());

    mockMvc
        .perform(
            delete("/api/platform/agents/{id}", agentIdForName(agentName))
                .param("expectedVersion", "0"))
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.code").value("version_conflict"));
    mockMvc
        .perform(
            delete("/api/platform/agents/{id}", agentIdForName(agentName))
                .param("expectedVersion", "1"))
        .andExpect(status().isNoContent());
    // 测试意图：验证 DELETE /api/platform/models/{*modelName}?expectedVersion=... 解除引用后成功
    // CAS 硬删除，返回 204 NoContent。
    mockMvc
        .perform(delete(modelPath(modelName)).param("expectedVersion", "1"))
        .andExpect(status().isNoContent());
    // catch-all 路由将集合路径解析为空名称；不接受 query 参数代替路径身份。
    mockMvc
        .perform(
            put("/api/platform/models")
                .param("providerName", providerName)
                .param("modelName", modelName)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(modelUpdate)))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.code").value("validation"));
    mockMvc
        .perform(
            delete("/api/platform/models")
                .param("providerName", providerName)
                .param("modelName", modelName)
                .param("expectedVersion", "1"))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.code").value("validation"));
    mockMvc
        .perform(
            delete("/api/platform/providers/{name}", providerName).param("expectedVersion", "1"))
        .andExpect(status().isNoContent());
  }

  /** Local Agent 的全部运行字段经持久化后按原值回读。 */
  @Test
  public void shouldRoundTripLocalRuntimeFields() throws Exception {
    String name = "local-fields-agent-" + System.nanoTime();
    Long environmentId = createAdminEnvironment("local-fields-env");
    AgentCreateDTO create = new AgentCreateDTO();
    create.setName(name);
    create.setDriver("local");
    create.setEnvironmentId(environmentId);
    create.setRuntime("claude");
    create.setModel("sonnet");
    create.setEffort("high");
    create.setNativeAgent("general-purpose");
    create.setLaunchArgs(List.of("--verbose", "--verbose"));
    create.setCliPermissions(List.of("SHARE"));
    JsonNode created =
        data(
            mockMvc
                .perform(
                    post("/api/platform/agents")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(create)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.runtime").value("claude"))
                .andExpect(jsonPath("$.model").value("sonnet"))
                .andExpect(jsonPath("$.effort").value("high"))
                .andExpect(jsonPath("$.nativeAgent").value("general-purpose"))
                .andExpect(jsonPath("$.launchArgs[0]").value("--verbose"))
                .andExpect(jsonPath("$.launchArgs[1]").value("--verbose"))
                .andExpect(jsonPath("$.cliPermissions[0]").value("SHARE"))
                .andReturn());

    AgentUpdateDTO update = new AgentUpdateDTO();
    update.setExpectedVersion(created.path("version").asLong());
    update.setDriver("local");
    update.setEnvironmentId(environmentId);
    update.setRuntime("pi");
    update.setModel("default-model");
    update.setEffort("medium");
    update.setLaunchArgs(List.of());
    update.setCliPermissions(List.of());
    mockMvc
        .perform(
            put("/api/platform/agents/{id}", Long.valueOf(created.path("id").asText()))
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(update)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.runtime").value("pi"))
        .andExpect(jsonPath("$.model").value("default-model"))
        .andExpect(jsonPath("$.effort").value("medium"))
        .andExpect(jsonPath("$.nativeAgent").doesNotExist())
        .andExpect(jsonPath("$.launchArgs").isEmpty())
        .andExpect(jsonPath("$.cliPermissions").isEmpty());
  }

  @Test
  void shouldRejectNullSubagentId() throws Exception {
    String suffix = Long.toString(System.nanoTime());
    String provider = "null-child-provider-" + suffix;
    createProvider(provider, null);
    SingleModelCreateDTO model = new SingleModelCreateDTO();
    model.setProviderName(provider);
    model.setName("null-child-model-" + suffix);
    configureExecutableModel(model);
    JsonNode created =
        data(
            mockMvc
                .perform(
                    post("/api/platform/models")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(model)))
                .andExpect(status().isCreated())
                .andReturn());
    String body =
        """
        {"name":"ag-invalid.null_subagent-1234","description":"子 Agent ID 不能为 null",
         "systemPrompt":"e2e","driver":"builtin","defaultModelId":"%s","variant":"default",
         "tools":[],"cliPermissions":["READ"],"subagentIds":[null],"launchArgs":[]}
        """
            .formatted(created.path("id").asText());
    mockMvc
        .perform(post("/api/platform/agents").contentType(MediaType.APPLICATION_JSON).content(body))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.code").value("validation"))
        .andExpect(jsonPath("$.detail").value("subagentIds[0] is required"));
  }

  /** A local Agent accepts an explicit null variant and leaves it out of the response. */
  @Test
  public void shouldRoundTripFlatAgentWithNullVariant() throws Exception {
    String name = "null-variant-agent-" + System.nanoTime();
    Long environmentId = createAdminEnvironment("null-variant-env");
    ObjectNode body = objectMapper.createObjectNode();
    body.put("name", name);
    body.put("driver", "local");
    body.put("environmentId", environmentId.toString());
    body.put("runtime", "claude");
    body.putNull("variant");
    body.putArray("tools");
    body.putArray("subagentIds");
    body.putArray("launchArgs");
    JsonNode created =
        data(
            mockMvc
                .perform(
                    post("/api/platform/agents")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body.toString()))
                .andExpect(status().isCreated())
                .andReturn());
    assertFalse(created.has("variant"), "wire responses omit unset local Agent variants");
    assertEquals(environmentId.toString(), created.path("environmentId").asText());
    assertTrue(created.path("id").isTextual());

    ObjectNode update = objectMapper.createObjectNode();
    update.put("driver", "local");
    update.put("environmentId", environmentId.toString());
    update.put("runtime", "claude");
    update.putNull("variant");
    update.putArray("tools");
    update.putArray("cliPermissions").add("READ");
    update.putArray("subagentIds");
    update.putArray("launchArgs");
    update.put("expectedVersion", created.path("version").asText());
    JsonNode updated =
        data(
            mockMvc
                .perform(
                    put("/api/platform/agents/{id}", agentIdForName(name))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(update.toString()))
                .andExpect(status().isOk())
                .andReturn());
    assertFalse(updated.has("variant"));
    assertEquals(environmentId.toString(), updated.path("environmentId").asText());
    assertEquals(created.path("id").asText(), updated.path("id").asText());
  }

  private void assertRejectedField(String collection, ObjectNode body, String detail)
      throws Exception {
    mockMvc
        .perform(
            post("/api/platform/" + collection)
                .contentType(MediaType.APPLICATION_JSON)
                .content(body.toString()))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.detail").value(detail));
  }

  private void assertAcceptedCreate(String collection, ObjectNode body) throws Exception {
    mockMvc
        .perform(
            post("/api/platform/" + collection)
                .contentType(MediaType.APPLICATION_JSON)
                .content(body.toString()))
        .andExpect(status().isCreated());
  }

  @Test
  public void shouldRejectInvalidAgentReferencesAndDatabaseIdContracts() throws Exception {
    String suffix = Long.toString(System.nanoTime());
    AgentCreateDTO malformed = new AgentCreateDTO();
    malformed.setName("malformed-agent-" + suffix);
    malformed.setDriver("builtin");
    malformed.setDefaultModelId(nextId());
    malformed.setVariant("default");
    mockMvc
        .perform(
            post("/api/platform/agents")
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(malformed)))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.code").value("validation"))
        .andExpect(jsonPath("$.errors.resource").doesNotExist());

    ObjectNode provider = objectMapper.createObjectNode();
    provider.put("name", "contract-provider-" + suffix);
    provider.put("providerType", "openai");
    assertRejectedField("providers", provider.deepCopy().put("id", "1"), "id is not allowed");
    assertAcceptedCreate("providers", provider);

    SingleModelCreateDTO idBasedModel = new SingleModelCreateDTO();
    idBasedModel.setProviderName(provider.get("name").asText());
    idBasedModel.setName("id-based-model-" + suffix);
    configureExecutableModel(idBasedModel);
    ObjectNode idBasedModelBody = objectMapper.valueToTree(idBasedModel);
    ObjectNode missingProvider = idBasedModelBody.deepCopy();
    missingProvider.remove("providerName");
    assertRejectedField("models", missingProvider, "providerName is required");
    assertRejectedField(
        "models",
        idBasedModelBody.deepCopy().put("unknownField", "1"),
        "unknownField is not allowed");
    assertAcceptedCreate("models", idBasedModelBody);

    AgentCreateDTO idBasedAgent = new AgentCreateDTO();
    idBasedAgent.setName("id-based-agent-" + suffix);
    idBasedAgent.setDriver("local");
    idBasedAgent.setRuntime("claude");
    idBasedAgent.setEnvironmentId(createAdminEnvironment("contract-env"));
    ObjectNode agent = objectMapper.valueToTree(idBasedAgent);
    assertRejectedField(
        "agents", agent.deepCopy().put("unknownField", "1"), "unknownField is not allowed");
    assertRejectedField("agents", agent.deepCopy().put("modelId", "1"), "modelId is not allowed");
    assertAcceptedCreate("agents", agent);

    // Only the collections are readable; one entry has no GET of its own.
    mockMvc.perform(get("/api/platform/providers/1")).andExpect(status().isMethodNotAllowed());
    mockMvc.perform(get("/api/platform/models/1")).andExpect(status().isMethodNotAllowed());
    mockMvc.perform(get("/api/platform/agents/1")).andExpect(status().isMethodNotAllowed());
    mockMvc
        .perform(
            put("/api/platform/models/1").contentType(MediaType.APPLICATION_JSON).content("{}"))
        .andExpect(status().isBadRequest());
    mockMvc
        .perform(delete("/api/platform/models/1").param("expectedVersion", "0"))
        .andExpect(status().isNotFound());
  }

  @Test
  void shouldRenameModelWithoutChangingReferencingAgent() throws Exception {
    String suffix = String.valueOf(System.nanoTime());
    String providerName = "provider-rename-" + suffix;
    String oldModelName = "vendor/old model-" + suffix;
    String newModelName = "vendor/new model-" + suffix;
    String agentName = "agent-cascade-" + suffix;

    ProviderCreateDTO provider = new ProviderCreateDTO();
    provider.setName(providerName);
    provider.setProviderType(ProviderType.OPENAI);
    mockMvc
        .perform(
            post("/api/platform/providers")
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(provider)))
        .andExpect(status().isCreated());

    SingleModelCreateDTO model = new SingleModelCreateDTO();
    model.setProviderName(providerName);
    model.setName(oldModelName);
    configureExecutableModel(model);
    JsonNode createdModel =
        data(
            mockMvc
                .perform(
                    post("/api/platform/models")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(model)))
                .andExpect(status().isCreated())
                .andReturn());

    Long modelId = Long.valueOf(createdModel.path("id").asText());
    AgentCreateDTO agent = new AgentCreateDTO();
    agent.setName(agentName);
    agent.setDriver("builtin");
    agent.setDefaultModelId(modelId);
    agent.setVariant("default");
    mockMvc
        .perform(
            post("/api/platform/agents")
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(agent)))
        .andExpect(status().isCreated());

    // 1. 验证通过 PUT /api/platform/models/{*oldModelName} 进行重命名
    SingleModelUpdateDTO renameUpdate = new SingleModelUpdateDTO();
    renameUpdate.setProviderName(providerName);
    renameUpdate.setName(newModelName);
    renameUpdate.setModelId(WIRE_MODEL_ID);
    renameUpdate.setDescription("renamed model description");
    renameUpdate.setConfig(model.getConfig());
    renameUpdate.setExpectedVersion(0L);

    JsonNode renamedResult =
        data(
            mockMvc
                .perform(
                    put(modelPath(oldModelName))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(renameUpdate)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.providerName").value(providerName))
                .andExpect(jsonPath("$.name").value(newModelName))
                .andExpect(jsonPath("$.version").value("1"))
                .andReturn());
    assertEquals(newModelName, renamedResult.path("name").asText());
    assertEquals(createdModel.path("createdAt").asText(), renamedResult.path("createdAt").asText());

    // 2. 验证旧路径更新返回 404
    mockMvc
        .perform(
            put(modelPath(oldModelName))
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(renameUpdate)))
        .andExpect(status().isNotFound());

    // 3. 验证模型列表已更新为新名称，旧名称不再存在
    JsonNode modelPage =
        data(mockMvc.perform(get("/api/platform/models")).andExpect(status().isOk()).andReturn());
    assertFalse(hasResult(modelPage, oldModelName));
    JsonNode listedRenamedModel = findResult(modelPage, newModelName);
    assertEquals(providerName, listedRenamedModel.path("providerName").asText());
    assertEquals("1", listedRenamedModel.path("version").asText());

    // 4. Agent references the stable model ID, so a name-only model rename does not update it.
    JsonNode agentPage =
        data(mockMvc.perform(get("/api/platform/agents")).andExpect(status().isOk()).andReturn());
    JsonNode listedAgent = findAgent(agentPage, agentName);
    assertEquals(modelId.toString(), listedAgent.path("defaultModelId").asText());
    assertEquals("default", listedAgent.path("variant").asText());
    assertEquals("0", listedAgent.path("version").asText());

    // 5. 即使目标 Model 属于另一个 Provider，rename 仍返回 409 duplicate。
    String otherModelName = "vendor/other-model-" + suffix;
    SingleModelCreateDTO otherModel = new SingleModelCreateDTO();
    String otherProviderName = "other-provider-" + suffix;
    ProviderCreateDTO otherProvider = new ProviderCreateDTO();
    otherProvider.setName(otherProviderName);
    otherProvider.setProviderType(ProviderType.OPENAI);
    mockMvc
        .perform(
            post("/api/platform/providers")
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(otherProvider)))
        .andExpect(status().isCreated());
    otherModel.setProviderName(otherProviderName);
    otherModel.setName(otherModelName);
    configureExecutableModel(otherModel);
    mockMvc
        .perform(
            post("/api/platform/models")
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(otherModel)))
        .andExpect(status().isCreated());

    SingleModelUpdateDTO conflictRename = new SingleModelUpdateDTO();
    conflictRename.setProviderName(providerName);
    conflictRename.setName(otherModelName);
    conflictRename.setModelId(WIRE_MODEL_ID);
    conflictRename.setConfig(model.getConfig());
    conflictRename.setExpectedVersion(1L);
    mockMvc
        .perform(
            put(modelPath(newModelName))
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(conflictRename)))
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.code").value("duplicate"))
        .andExpect(jsonPath("$.errors.resource").doesNotExist());

    // 全局名称跨 Provider 与 MODEL/GROUP 唯一：合法组也不能占用已有 Model 名。
    ModelGroupMemberDTO member = new ModelGroupMemberDTO();
    member.setModelName(otherModelName);
    member.setVariant("default");
    ModelGroupConfigDTO group = new ModelGroupConfigDTO();
    group.setMembers(List.of(member));
    group.setFallbackStatusCodes(List.of(429));
    group.setCooldownSeconds(0);
    ModelGroupCreateDTO duplicateGroup = new ModelGroupCreateDTO();
    duplicateGroup.setName(newModelName);
    duplicateGroup.setGroup(group);
    mockMvc
        .perform(
            post("/api/platform/models")
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(duplicateGroup)))
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.code").value("duplicate"));
    otherModel.setName(newModelName);
    mockMvc
        .perform(
            post("/api/platform/models")
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(otherModel)))
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.code").value("duplicate"));

    // 验证目标冲突回滚后原模型及 Agent 保持冲突尝试前状态
    JsonNode agentPageAfterConflict =
        data(mockMvc.perform(get("/api/platform/agents")).andExpect(status().isOk()).andReturn());
    JsonNode agentAfterConflict = findAgent(agentPageAfterConflict, agentName);
    assertEquals(modelId.toString(), agentAfterConflict.path("defaultModelId").asText());
    assertEquals("0", agentAfterConflict.path("version").asText());

    // 6. 验证 expectedVersion 过期时触发 CAS 版本冲突 409
    SingleModelUpdateDTO staleRename = new SingleModelUpdateDTO();
    staleRename.setProviderName(providerName);
    staleRename.setName("vendor/stale-model-" + suffix);
    staleRename.setModelId(WIRE_MODEL_ID);
    staleRename.setConfig(model.getConfig());
    staleRename.setExpectedVersion(0L);
    mockMvc
        .perform(
            put(modelPath(newModelName))
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(staleRename)))
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.code").value("version_conflict"))
        .andExpect(jsonPath("$.errors.resource").doesNotExist());

    // 7. 验证非法名称返回 400 validation
    SingleModelUpdateDTO invalidRename = new SingleModelUpdateDTO();
    invalidRename.setProviderName(providerName);
    invalidRename.setName("   ");
    invalidRename.setModelId(WIRE_MODEL_ID);
    invalidRename.setConfig(model.getConfig());
    invalidRename.setExpectedVersion(1L);
    mockMvc
        .perform(
            put(modelPath(newModelName))
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(invalidRename)))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.code").value("validation"))
        .andExpect(jsonPath("$.errors.resource").doesNotExist());
  }

  /** Invalid flat Agent tool selections are rejected at the HTTP boundary. */
  @Test
  void shouldRejectUnknownAgentToolsAtTheHttpBoundary() throws Exception {
    String suffix = Long.toString(System.nanoTime());
    String providerName = "config-boundary-provider-" + suffix;
    ProviderCreateDTO provider = new ProviderCreateDTO();
    provider.setName(providerName);
    provider.setProviderType(ProviderType.OPENAI);
    mockMvc
        .perform(
            post("/api/platform/providers")
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(provider)))
        .andExpect(status().isCreated());

    SingleModelCreateDTO model = new SingleModelCreateDTO();
    model.setProviderName(providerName);
    model.setName("config-boundary-model-" + suffix);
    configureExecutableModel(model);
    JsonNode modelData =
        data(
            mockMvc
                .perform(
                    post("/api/platform/models")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(model)))
                .andExpect(status().isCreated())
                .andReturn());

    String agentName = "config-boundary-agent-" + suffix;
    AgentCreateDTO create = new AgentCreateDTO();
    create.setName(agentName);
    create.setDriver("builtin");
    create.setDefaultModelId(Long.valueOf(modelData.path("id").asText()));
    create.setVariant("default");
    mockMvc
        .perform(
            post("/api/platform/agents")
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(create)))
        .andExpect(status().isCreated());

    AgentUpdateDTO update = new AgentUpdateDTO();
    update.setExpectedVersion(0L);
    update.setDriver("builtin");
    update.setDefaultModelId(create.getDefaultModelId());
    update.setVariant("default");
    update.setTools(List.of("missing_tool"));

    mockMvc
        .perform(
            put("/api/platform/agents/{id}", agentIdForName(agentName))
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(update)))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.code").value("validation"))
        .andExpect(jsonPath("$.detail").value("unknown agent tool: missing_tool"));
  }

  /** 组配置的结构错误由共享 codec 在产生处按 validation 拒绝，而不是变成内部错误。 */
  @Test
  void shouldRejectInvalidModelGroupShapeAtTheHttpBoundary() throws Exception {
    ModelGroupMemberDTO member = new ModelGroupMemberDTO();
    member.setModelName("p/m");
    member.setVariant("default");
    ModelGroupConfigDTO group = new ModelGroupConfigDTO();
    group.setMembers(List.of(member));
    group.setFallbackStatusCodes(List.of(429, 429));
    group.setCooldownSeconds(0);
    ModelGroupCreateDTO create = new ModelGroupCreateDTO();
    create.setName("bad-group-" + System.nanoTime());
    create.setGroup(group);

    mockMvc
        .perform(
            post("/api/platform/models")
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(create)))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.code").value("validation"))
        .andExpect(
            jsonPath("$.detail")
                .value("group.fallbackStatusCodes must not contain duplicate statuses"));
  }

  /** Provider 创建只接受 SET 凭据：KEEP/CLEAR 属于更新语义，按 validation 拒绝。 */
  @Test
  void shouldRejectNonSetCredentialOnProviderCreate() throws Exception {
    for (String operation : List.of("KEEP", "CLEAR")) {
      ObjectNode body = objectMapper.createObjectNode();
      body.put("name", "provider-" + operation.toLowerCase() + "-" + System.nanoTime());
      body.put("providerType", "openai");
      body.set("credential", objectMapper.valueToTree(Map.of("operation", operation)));
      mockMvc
          .perform(
              post("/api/platform/providers")
                  .contentType(MediaType.APPLICATION_JSON)
                  .content(body.toString()))
          .andExpect(status().isBadRequest())
          .andExpect(jsonPath("$.code").value("validation"))
          .andExpect(jsonPath("$.detail").value("credential must use the SET operation on create"));
    }
  }

  @Test
  void shouldDeleteDirectlyAtCurrentVersionAndClearDirectShares() throws Exception {
    String name = "delete-" + System.nanoTime();
    Long environmentId = createAdminEnvironment("delete-env");
    AgentCreateDTO create = new AgentCreateDTO();
    create.setName(name);
    create.setDriver("local");
    create.setEnvironmentId(environmentId);
    create.setRuntime("pi");
    JsonNode agent =
        data(
            mockMvc
                .perform(
                    post("/api/platform/agents")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(create)))
                .andExpect(status().isCreated())
                .andReturn());
    Long agentId = Long.valueOf(agent.path("id").asText());
    Long recipient =
        accounts.create("agent-recipient", "share-test-password", StudioRole.USER).id();
    String shares = "/api/platform/agents/" + agentId + "/shares";
    mockMvc.perform(get(shares)).andExpect(status().isOk()).andExpect(jsonPath("$").isEmpty());
    mockMvc.perform(put(shares + "/" + recipient)).andExpect(status().isNoContent());
    mockMvc
        .perform(
            delete("/api/platform/agents/{id}", agentIdForName(name))
                .param("expectedVersion", "99"))
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.code").value("version_conflict"));
    mockMvc
        .perform(get(shares))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.length()").value(1))
        .andExpect(jsonPath("$[0].userId").value(recipient.toString()));
    mockMvc
        .perform(
            delete("/api/platform/agents/{id}", agentIdForName(name)).param("expectedVersion", "0"))
        .andExpect(status().isNoContent());

    assertEquals(
        0,
        jdbc.sql("select count(*) from agent_share where agent_id=:agent")
            .param("agent", agentId)
            .query(Integer.class)
            .single());
  }

  private Long agentIdForName(String name) {
    return jdbc.sql("select id from agent where name=:name")
        .param("name", name)
        .query(Long.class)
        .single();
  }

  @Test
  public void cliPermissionsRequireDistinctSupportedValues() throws Exception {
    Long environmentId = createAdminEnvironment("delegation-flag-env");
    ObjectNode body = objectMapper.createObjectNode();
    body.put("name", "delegation-flag-" + System.nanoTime());
    body.put("driver", "local");
    body.put("environmentId", environmentId.toString());
    body.put("runtime", "claude");
    body.putArray("tools");
    body.putArray("subagentIds");
    body.putArray("launchArgs");

    JsonNode created =
        data(
            mockMvc
                .perform(
                    post("/api/platform/agents")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body.toString()))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.cliPermissions[0]").value("READ"))
                .andReturn());

    for (String invalid :
        List.of(
            "\"READ\"",
            "1",
            "null",
            "[null]",
            "[\"READ\",\"READ\"]",
            "[\"ADMIN\"]",
            "[\"read\"]",
            "[\" READ\"]")) {
      ObjectNode bad = body.deepCopy();
      bad.put("name", "invalid-flag-" + System.nanoTime());
      bad.set("cliPermissions", objectMapper.readTree(invalid));
      String invalidBody = bad.toString();
      mockMvc
          .perform(
              post("/api/platform/agents")
                  .contentType(MediaType.APPLICATION_JSON)
                  .content(invalidBody))
          .andExpect(status().isBadRequest());
    }

    Long id = Long.valueOf(created.path("id").asText());
    ObjectNode update = body.deepCopy();
    update.remove("name");
    update.put("expectedVersion", created.path("version").asText());
    mockMvc
        .perform(
            put("/api/platform/agents/{id}", id)
                .contentType(MediaType.APPLICATION_JSON)
                .content(update.toString()))
        .andExpect(status().isBadRequest());
    update.putArray("cliPermissions").add("COLLABORATE");
    mockMvc
        .perform(
            put("/api/platform/agents/{id}", id)
                .contentType(MediaType.APPLICATION_JSON)
                .content(update.toString()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.cliPermissions[0]").value("COLLABORATE"));
  }

  private Long createAdminEnvironment(String prefix) {
    Long ownerId =
        jdbc.sql("select id from user_account where username='kkstudio'")
            .query(Long.class)
            .single();
    Long environmentId = nextId();
    jdbc.sql(
            "insert into environment(id,owner_user_id,name,config) values"
                + " (:id,:owner,:name,'{}'::jsonb)")
        .param("id", environmentId)
        .param("owner", ownerId)
        .param("name", prefix + "-" + environmentId.toString().substring(0, 8))
        .update();
    return environmentId;
  }

  private JsonNode data(MvcResult result) throws Exception {
    return objectMapper.readTree(result.getResponse().getContentAsString());
  }

  private static boolean hasResult(JsonNode page, String name) {
    for (JsonNode result : page) {
      if (name.equals(result.path("name").asText())) {
        return true;
      }
    }
    return false;
  }

  private static JsonNode findAgent(JsonNode agents, String name) {
    for (JsonNode agent : agents) {
      if (name.equals(agent.path("name").asText())) {
        return agent;
      }
    }
    throw new AssertionError("missing agent: " + name);
  }

  private static JsonNode findResult(JsonNode page, String name) {
    for (JsonNode result : page) {
      if (name.equals(result.path("name").asText())) {
        return result;
      }
    }
    throw new AssertionError("missing page result: " + name);
  }

  private static URI modelPath(String modelName) {
    // provider 不是路径身份的一部分；URI 预编码保留名称中的空格及斜杠。
    return URI.create(
        "/api/platform/models/" + UriUtils.encodePath(modelName, StandardCharsets.UTF_8));
  }

  private static void configureExecutableModel(SingleModelCreateDTO model) {
    // wire 模型标识与逻辑 name 独立：这里刻意取不同值，证明 API 契约同时暴露二者。
    model.setModelId(WIRE_MODEL_ID);
    ModelConfigDTO config = new ModelConfigDTO();
    ModelLimitDTO limit = new ModelLimitDTO();
    limit.setContext(32768);
    limit.setOutput(4096);
    config.setLimit(limit);
    ModelAbilitiesDTO abilities = new ModelAbilitiesDTO();
    abilities.setTools(true);
    abilities.setReasoning(false);
    abilities.setInputModalities(List.of(ModelInputModality.TEXT));
    config.setAbilities(abilities);
    ModelPricingDTO pricing = new ModelPricingDTO();
    ModelRateSetDTO base = new ModelRateSetDTO();
    base.setInput(BigDecimal.ZERO);
    base.setOutput(BigDecimal.ZERO);
    base.setCacheRead(BigDecimal.ZERO);
    base.setCacheWrite(BigDecimal.ZERO);
    base.setCacheWriteByTtl(Map.of());
    base.setReasoning(null);
    pricing.setBase(base);
    pricing.setRules(List.of());
    pricing.setChanges(List.of());
    config.setPricing(pricing);
    ModelVariantDTO variant = new ModelVariantDTO();
    variant.setId("default");
    variant.setPromptCacheRetention(PromptCacheRetention.NONE);
    config.setVariants(List.of(variant));
    config.setDefaultVariant("default");
    model.setConfig(config);
  }
}
