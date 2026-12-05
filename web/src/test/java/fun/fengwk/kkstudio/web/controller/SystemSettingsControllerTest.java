package fun.fengwk.kkstudio.web.controller;

import static org.hamcrest.Matchers.contains;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import fun.fengwk.kkstudio.web.WebPostgresTestSupport;

import java.util.List;
import java.util.function.Consumer;

/**
 * {@code SystemSettingsController} 的端到端测试。
 *
 * <p>验证：GET 返回安全默认聚合（version="0"）；PUT 以 expectedVersion CAS 完整替换并返回新版本；陈旧版本 → 409 （version_conflict
 * 错误码）；非法聚合、未知字段与缺失 expectedVersion → 400。
 */
@AutoConfigureMockMvc
public class SystemSettingsControllerTest extends WebPostgresTestSupport {

  @Autowired private MockMvc mockMvc;
  @Autowired private ObjectMapper objectMapper;

  @Test
  public void getReturnsSafeDefaultAggregateWithVersionZero() throws Exception {
    mockMvc
        .perform(get("/api/platform/settings"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.version").value("0"))
        .andExpect(jsonPath("$.tool.modelGatewayBusyRetryMillis").value("5000"))
        .andExpect(jsonPath("$.tool.permission['shell'][0].pattern").value("*"))
        .andExpect(jsonPath("$.tool.permission['shell'][0].action").value("ask"))
        .andExpect(jsonPath("$.aiRuntime.retryBackoffStrategy").value("EXPONENTIAL"))
        .andExpect(jsonPath("$.aiRuntime.retryMaxRetries").value(3))
        // 压缩模型默认未配置（可空引用在 wire 上省略）；回复预留默认 16,384。
        .andExpect(jsonPath("$.aiRuntime.compactionModel").doesNotExist())
        .andExpect(jsonPath("$.aiRuntime.compactionKeepRecentTokens").value(20000))
        .andExpect(jsonPath("$.tool.maxOutputMib").value(16))
        .andExpect(jsonPath("$.storageMedia.imageTier").value("1080P"))
        .andExpect(jsonPath("$.storageMedia.maxImagesPerRequest").value(20))
        // 仓库/Web 约定：Long 字段（时长/字节）在 wire 上输出十进制字符串；Integer 字段为数值。
        .andExpect(jsonPath("$.environment.heartbeatTimeoutMillis").value("60000"))
        .andExpect(jsonPath("$.backendNetwork.proxyUrl").doesNotExist())
        .andExpect(jsonPath("$.backendNetwork.noProxyHosts").value("localhost,127.*,::1"))
        .andExpect(jsonPath("$.mux.stunUrls[0]").value("stun:stun.cloudflare.com:3478"))
        .andExpect(jsonPath("$.advanced.applicationEventQueueCapacity").value(512))
        .andExpect(jsonPath("$.createdAt").exists())
        .andExpect(jsonPath("$.updatedAt").exists());
  }

  /**
   * Use a fresh snapshot: the database fixture resets between tests but a shared snapshot does not.
   */
  @DirtiesContext(methodMode = DirtiesContext.MethodMode.BEFORE_METHOD)
  @Test
  public void imageInputSettingsExposeOnlyEffectiveImageLimit() throws Exception {
    String body =
        bodyFromGet(
            update -> {
              update.put("expectedVersion", "0");
              update
                  .withObject("storageMedia")
                  .put("imageTier", "720P")
                  .put("maxImagesPerRequest", 8);
            });
    mockMvc
        .perform(
            put("/api/platform/settings").contentType(MediaType.APPLICATION_JSON).content(body))
        .andExpect(status().isOk());

    for (String uri :
        List.of(
            "/api/platform/settings/image-input",
            "/api/platform/settings/image-input?modelName=unknown-model")) {
      JsonNode imageInput =
          objectMapper.readTree(
              mockMvc
                  .perform(get(uri))
                  .andExpect(status().isOk())
                  .andReturn()
                  .getResponse()
                  .getContentAsString());
      assertEquals(1, imageInput.size());
      assertEquals(8, imageInput.path("maxImagesPerRequest").asInt());
    }
  }

  @Test
  public void schemaReturnsOrderedSectionsGroupsAndFields() throws Exception {
    mockMvc
        .perform(get("/api/platform/settings/schema"))
        .andExpect(status().isOk())
        // section 顺序：aiRuntime -> tool -> environment -> backendNetwork -> storageMedia -> mux
        // -> advanced（General 是前端本地 tab，不在 server schema）。
        .andExpect(jsonPath("$.sections[0].key").value("aiRuntime"))
        .andExpect(jsonPath("$.sections[1].key").value("tool"))
        .andExpect(jsonPath("$.sections[2].key").value("environment"))
        .andExpect(jsonPath("$.sections[3].key").value("backendNetwork"))
        .andExpect(jsonPath("$.sections[4].key").value("storageMedia"))
        .andExpect(jsonPath("$.sections[5].key").value("mux"))
        .andExpect(jsonPath("$.sections[6].key").value("advanced"))
        // 精确顺序断言：每个 section 的完整 key 序列必须与基线 tabs 完全一致。
        .andExpect(
            jsonPath("$.sections[*].key")
                .value(
                    contains(
                        "aiRuntime",
                        "tool",
                        "environment",
                        "backendNetwork",
                        "storageMedia",
                        "mux",
                        "advanced")))
        // custom atomic leaf、HTTP 名单和自动压缩组的顺序与路径。
        .andExpect(jsonPath("$.sections[1].groups[0].fields[0].path").value("tool.permission"))
        .andExpect(
            jsonPath("$.sections[0].groups[*].key")
                .value(
                    contains(
                        "aiRuntime.retry",
                        "aiRuntime.httpErrors",
                        "aiRuntime.compaction",
                        "aiRuntime.subagent")))
        .andExpect(
            jsonPath("$.sections[0].groups[1].fields[0].path")
                .value("aiRuntime.modelHttpRetryStatusCodes"))
        .andExpect(jsonPath("$.sections[0].groups[1].fields.length()").value(1))
        .andExpect(jsonPath("$.sections[0].groups[1].fields[0].type").value("INTEGER_LIST"))
        .andExpect(jsonPath("$.sections[0].groups[1].fields[0].nullable").value(false))
        .andExpect(jsonPath("$.sections[0].groups[1].fields[0].min").value(400))
        .andExpect(jsonPath("$.sections[0].groups[1].fields[0].max").value(599))
        .andExpect(
            jsonPath("$.sections[0].groups[2].fields[0].path").value("aiRuntime.compactionModel"))
        // field 最小结构：path/labelKey/type/nullable；min/max/options 由 server 表达。
        .andExpect(jsonPath("$.sections[0].groups[2].fields[0].type").value("MODEL_SELECTION"))
        .andExpect(jsonPath("$.sections[0].groups[2].fields[0].nullable").value(true))
        .andExpect(
            jsonPath("$.sections[0].groups[2].fields[1].path")
                .value("aiRuntime.compactionKeepRecentTokens"))
        .andExpect(jsonPath("$.sections[0].groups[2].fields[1].type").value("INTEGER"))
        .andExpect(jsonPath("$.sections[0].groups[2].fields[1].min").value(1))
        // ENUM options 由 server 表达。
        .andExpect(jsonPath("$.sections[0].groups[0].fields[1].type").value("ENUM"))
        .andExpect(jsonPath("$.sections[0].groups[0].fields[1].options[0].value").value("FIXED"))
        .andExpect(
            jsonPath("$.sections[0].groups[0].fields[1].options[1].value").value("EXPONENTIAL"))
        // PERMISSION options 由 server 表达。
        .andExpect(jsonPath("$.sections[1].groups[0].fields[0].options[0].value").value("allow"))
        .andExpect(jsonPath("$.sections[1].groups[0].fields[0].options[1].value").value("ask"))
        .andExpect(jsonPath("$.sections[1].groups[0].fields[0].options[2].value").value("deny"))
        .andExpect(jsonPath("$.sections[1].groups[0].key").value("tool.permission"))
        .andExpect(jsonPath("$.sections[1].groups[1].fields[0].path").value("tool.maxOutputMib"))
        .andExpect(jsonPath("$.sections[1].groups[1].fields[0].min").value(1))
        .andExpect(jsonPath("$.sections[1].groups[1].fields[0].max").value(100))
        .andExpect(jsonPath("$.sections[0].groups[2].fields.length()").value(2))
        .andExpect(jsonPath("$.sections[2].groups[0].fields[0].min").value(30000))
        .andExpect(jsonPath("$.sections[5].groups[0].key").value("stun"))
        .andExpect(jsonPath("$.sections[5].groups[0].fields[0].path").value("mux.stunUrls"))
        .andExpect(jsonPath("$.sections[5].groups[0].fields[0].type").value("TEXT_LIST"))
        .andExpect(jsonPath("$.sections[5].groups[0].fields[0].max").value(16));
  }

  @Test
  public void putReplacesTheCompleteAggregateWithCas() throws Exception {
    String first =
        bodyFromGet(
            body -> {
              body.put("expectedVersion", "0");
              body.withObject("tool").put("modelGatewayBusyRetryMillis", "6000");
              body.withObject("mux").putArray("stunUrls").add("stuns:turn.example:5349");
            });
    mockMvc
        .perform(
            put("/api/platform/settings").contentType(MediaType.APPLICATION_JSON).content(first))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.version").value("1"))
        .andExpect(jsonPath("$.tool.modelGatewayBusyRetryMillis").value("6000"))
        .andExpect(jsonPath("$.mux.stunUrls[0]").value("stuns:turn.example:5349"));

    // 再次 PUT 必须使用最新版本。
    String second =
        bodyFromGet(
            body -> {
              body.put("expectedVersion", "1");
              body.withObject("tool").put("modelGatewayBusyRetryMillis", "7000");
            });
    mockMvc
        .perform(
            put("/api/platform/settings").contentType(MediaType.APPLICATION_JSON).content(second))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.version").value("2"))
        .andExpect(jsonPath("$.tool.modelGatewayBusyRetryMillis").value("7000"));
  }

  @Test
  public void putWithStaleExpectedVersionReturns409() throws Exception {
    String body =
        bodyFromGet(
            update -> {
              update.put("expectedVersion", "99");
              update.withObject("tool").put("modelGatewayBusyRetryMillis", "6000");
            });
    mockMvc
        .perform(
            put("/api/platform/settings").contentType(MediaType.APPLICATION_JSON).content(body))
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.code").value("version_conflict"))
        .andExpect(jsonPath("$.errors.expectedVersion").value("99"))
        .andExpect(jsonPath("$.errors.actualVersion").value("0"));
  }

  @Test
  public void putWithMalformedVersionReturns400() throws Exception {
    String body =
        bodyFromGet(
            update -> {
              update.put("expectedVersion", "not-a-version");
            });
    mockMvc
        .perform(
            put("/api/platform/settings").contentType(MediaType.APPLICATION_JSON).content(body))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.code").value("validation"));
  }

  @Test
  public void putWithInvalidAggregateReturns400() throws Exception {
    // processor heartbeat 不得 >= lease：跨字段校验在持久化前拒绝。
    String body =
        bodyFromGet(
            update -> {
              update.put("expectedVersion", "0");
              update.withObject("advanced").put("processorHeartbeatIntervalMillis", "60000");
            });
    mockMvc
        .perform(
            put("/api/platform/settings").contentType(MediaType.APPLICATION_JSON).content(body))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.code").value("validation"));
  }

  @Test
  public void putWithUnknownFieldReturns400() throws Exception {
    String body =
        bodyFromGet(
            update -> {
              update.put("expectedVersion", "0");
              update.put("bogusSection", true);
            });
    mockMvc
        .perform(
            put("/api/platform/settings").contentType(MediaType.APPLICATION_JSON).content(body))
        .andExpect(status().isBadRequest());
  }

  @Test
  public void putWithoutExpectedVersionReturns400() throws Exception {
    String body = bodyFromGet(update -> {});
    mockMvc
        .perform(
            put("/api/platform/settings").contentType(MediaType.APPLICATION_JSON).content(body))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.code").value("validation"));
  }

  /** PUT/GET 验证代理持久化与明确直连；空 bypass 不能被折叠成默认值。 */
  @Test
  public void backendNetworkRoundTripsAndCanReturnToDirect() throws Exception {
    String proxy =
        bodyFromGet(
            update -> {
              update.put("expectedVersion", "0");
              update.withObject("backendNetwork").put("proxyUrl", "http://proxy:3128");
              update.withObject("backendNetwork").put("noProxyHosts", "");
            });
    mockMvc
        .perform(
            put("/api/platform/settings").contentType(MediaType.APPLICATION_JSON).content(proxy))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.version").value("1"))
        .andExpect(jsonPath("$.backendNetwork.proxyUrl").value("http://proxy:3128"))
        .andExpect(jsonPath("$.backendNetwork.noProxyHosts").value(""));
    mockMvc
        .perform(get("/api/platform/settings"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.backendNetwork.proxyUrl").value("http://proxy:3128"))
        .andExpect(jsonPath("$.backendNetwork.noProxyHosts").value(""));
    String direct =
        bodyFromGet(
            update -> {
              update.put("expectedVersion", "1");
              update.withObject("backendNetwork").putNull("proxyUrl");
            });
    mockMvc
        .perform(
            put("/api/platform/settings").contentType(MediaType.APPLICATION_JSON).content(direct))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.version").value("2"))
        .andExpect(jsonPath("$.backendNetwork.proxyUrl").doesNotExist())
        .andExpect(jsonPath("$.backendNetwork.noProxyHosts").value(""));
  }

  /** 非法代理/凭据 fail-closed：400 消息不含敏感输入，默认行与 CAS 版本均不变。 */
  @Test
  public void invalidNetworkNeverWritesOrEchoesCredentials() throws Exception {
    for (String url :
        List.of(
            "http://proxy",
            "https://proxy:3128",
            "socks5://proxy:1080",
            "http://synthetic-user:synthetic-password@proxy:3128",
            "http://proxy:3128/path")) {
      String body =
          bodyFromGet(
              update -> {
                update.put("expectedVersion", "0");
                update.withObject("backendNetwork").put("proxyUrl", url);
              });
      MvcResult result =
          mockMvc
              .perform(
                  put("/api/platform/settings")
                      .contentType(MediaType.APPLICATION_JSON)
                      .content(body))
              .andExpect(status().isBadRequest())
              .andExpect(jsonPath("$.code").value("validation"))
              .andReturn();
      String response = result.getResponse().getContentAsString();
      assertFalse(response.contains("synthetic-user"));
      assertFalse(response.contains("synthetic-password"));
      assertFalse(response.contains(url));
    }
    mockMvc
        .perform(get("/api/platform/settings"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.version").value("0"))
        .andExpect(jsonPath("$.backendNetwork.proxyUrl").doesNotExist())
        .andExpect(jsonPath("$.backendNetwork.noProxyHosts").value("localhost,127.*,::1"));
  }

  @Test
  public void processorHeartbeatCrossFieldViolationReturnsFieldError() throws Exception {
    String body =
        bodyFromGet(
            update -> {
              update.put("expectedVersion", "0");
              update.withObject("advanced").put("processorHeartbeatIntervalMillis", "15001");
            });
    mockMvc
        .perform(
            put("/api/platform/settings").contentType(MediaType.APPLICATION_JSON).content(body))
        .andExpect(status().isBadRequest())
        .andExpect(
            jsonPath("$.errors['advanced.processorHeartbeatIntervalMillis']")
                .value(
                    "advanced.processorHeartbeatIntervalMillis must not exceed half of processorLeaseDurationMillis"));
  }

  @Test
  public void heartbeatTimeoutBelowDaemonHeartbeatWindowReturnsFieldError() throws Exception {
    String body =
        bodyFromGet(
            update -> {
              update.put("expectedVersion", "0");
              update.withObject("environment").put("heartbeatTimeoutMillis", "29999");
            });
    mockMvc
        .perform(
            put("/api/platform/settings").contentType(MediaType.APPLICATION_JSON).content(body))
        .andExpect(status().isBadRequest())
        .andExpect(
            jsonPath("$.errors['environment.heartbeatTimeoutMillis']")
                .value("environment.heartbeatTimeoutMillis must be at least 30000"));
  }

  /** 完整 wire 请求严格拒绝缺 backendNetwork、缺 bypass、错误类型和额外运行期开关。 */
  @Test
  public void rejectsMissingAndMalformedNetworkWireFields() throws Exception {
    List<Consumer<ObjectNode>> invalidShapes =
        List.of(
            update -> update.remove("backendNetwork"),
            update -> update.putNull("backendNetwork"),
            update -> update.withObject("backendNetwork").remove("noProxyHosts"),
            update -> update.withObject("backendNetwork").putNull("noProxyHosts"),
            update -> update.withObject("backendNetwork").put("proxyUrl", 1),
            update -> update.withObject("backendNetwork").put("proxyUrl", true),
            update -> update.withObject("backendNetwork").put("noProxyHosts", 1),
            update -> update.withObject("backendNetwork").put("noProxyHosts", true),
            update -> update.withObject("backendNetwork").put("enabled", true));
    for (Consumer<ObjectNode> invalid : invalidShapes) {
      String body =
          bodyFromGet(
              update -> {
                update.put("expectedVersion", "0");
                invalid.accept(update);
              });
      mockMvc
          .perform(
              put("/api/platform/settings").contentType(MediaType.APPLICATION_JSON).content(body))
          .andExpect(status().isBadRequest());
    }
    mockMvc
        .perform(get("/api/platform/settings"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.version").value("0"));
  }

  /** 压缩模型引用与预算的完整 wire 往返：设置模型（含组）、清空回 null、非法引用 400。 */
  @Test
  public void compactionModelRoundTrips() throws Exception {
    String withModel =
        bodyFromGet(
            update -> {
              update.put("expectedVersion", "0");
              update
                  .withObject("aiRuntime")
                  .withObject("compactionModel")
                  .put("modelName", "fallback-group");
            });
    mockMvc
        .perform(
            put("/api/platform/settings")
                .contentType(MediaType.APPLICATION_JSON)
                .content(withModel))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.version").value("1"))
        .andExpect(jsonPath("$.aiRuntime.compactionModel.modelName").value("fallback-group"))
        .andExpect(jsonPath("$.aiRuntime.compactionModel.variant").doesNotExist())
        .andExpect(jsonPath("$.aiRuntime.compactionKeepRecentTokens").value(20000));
    mockMvc
        .perform(get("/api/platform/settings"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.aiRuntime.compactionModel.modelName").value("fallback-group"));

    String cleared =
        bodyFromGet(
            update -> {
              update.put("expectedVersion", "1");
              update.withObject("aiRuntime").putNull("compactionModel");
            });
    mockMvc
        .perform(
            put("/api/platform/settings").contentType(MediaType.APPLICATION_JSON).content(cleared))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.version").value("2"))
        .andExpect(jsonPath("$.aiRuntime.compactionModel").doesNotExist())
        .andExpect(jsonPath("$.aiRuntime.compactionKeepRecentTokens").value(20000));

    Consumer<ObjectNode> stringModel =
        update -> update.withObject("aiRuntime").put("compactionModel", "not-an-object");
    Consumer<ObjectNode> variantWithoutModel =
        update -> update.withObject("aiRuntime").withObject("compactionModel").put("variant", "v");
    Consumer<ObjectNode> blankModelName =
        update ->
            update.withObject("aiRuntime").withObject("compactionModel").put("modelName", " ");
    for (Consumer<ObjectNode> invalid : List.of(stringModel, variantWithoutModel, blankModelName)) {
      String body =
          bodyFromGet(
              update -> {
                update.put("expectedVersion", "2");
                invalid.accept(update);
              });
      mockMvc
          .perform(
              put("/api/platform/settings").contentType(MediaType.APPLICATION_JSON).content(body))
          .andExpect(status().isBadRequest());
    }
    mockMvc
        .perform(get("/api/platform/settings"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.version").value("2"))
        .andExpect(jsonPath("$.aiRuntime.compactionModel").doesNotExist())
        .andExpect(jsonPath("$.aiRuntime.compactionKeepRecentTokens").value(20000));
  }

  private String bodyFromGet(Consumer<ObjectNode> mutator) throws Exception {
    MvcResult result =
        mockMvc.perform(get("/api/platform/settings")).andExpect(status().isOk()).andReturn();
    JsonNode data = objectMapper.readTree(result.getResponse().getContentAsString());
    assertNotNull(data, "GET must return the settings resource");
    ObjectNode body = ((ObjectNode) data).deepCopy();
    // version / createdAt / updatedAt 是只读输出，写请求 DTO 没有这些字段，必须先剔除。
    body.remove("version");
    body.remove("createdAt");
    body.remove("updatedAt");
    mutator.accept(body);
    return objectMapper.writeValueAsString(body);
  }
}
