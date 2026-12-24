package fun.fengwk.kkstudio.web.controller;

import static org.hamcrest.Matchers.nullValue;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;

import fun.fengwk.kkstudio.common.json.JsonValues;
import fun.fengwk.kkstudio.harness.api.entry.ModelSelection;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessModelRequestDebugDTO;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessModelSelectionDTO;

import java.time.Instant;

/** Thread 的 Model Request Debug 只读投影端点。 */
class HarnessModelRequestDebugControllerTest extends HarnessThreadControllerTestSupport {

  /** 意图：草稿 model/environment 只读转发到 Debug 服务，响应仅含剩余字段且不触碰 Runtime。 */
  @Test
  void modelRequestDebugReturnsStructuredPreviewWithoutTouchingRuntime() throws Exception {
    ModelSelection draftModel = new ModelSelection("draft-model", "draft-variant");
    when(modelRequestDebugService.getModelRequestDebug(
            PRINCIPAL.userId(), id(1), draftModel, "env-c"))
        .thenReturn(sampleDebug());

    mockMvc
        .perform(
            post("/api/harness/builtin/threads/" + idText(1) + "/model-request-debug")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    "{\"model\":{\"modelName\":\"draft-model\","
                        + "\"variant\":\"draft-variant\"},\"environmentName\":\"env-c\"}"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.generatedAt").exists())
        .andExpect(jsonPath("$.model.modelName").value("model"))
        .andExpect(jsonPath("$.model.variant").value("default"))
        .andExpect(jsonPath("$.environmentName").value(nullValue()))
        .andExpect(jsonPath("$.planningError").value(nullValue()))
        .andExpect(jsonPath("$.historySummary.messages[0].role").value("USER"))
        .andExpect(jsonPath("$.historySummary.messages[0].contentCount").value(1))
        .andExpect(jsonPath("$.kind").doesNotExist())
        .andExpect(jsonPath("$.systemInstruction").doesNotExist())
        .andExpect(jsonPath("$.tools").doesNotExist())
        .andExpect(jsonPath("$.subagents").doesNotExist())
        .andExpect(jsonPath("$.cacheControl").doesNotExist())
        .andExpect(jsonPath("$.frozenInvocation").doesNotExist());

    verify(modelRequestDebugService)
        .getModelRequestDebug(PRINCIPAL.userId(), id(1), draftModel, "env-c");
    // Debug 是纯查询：Controller 不得调用任何 Runtime 控制面方法。
    verifyNoInteractions(runtime);
  }

  /** 意图：缺省 environmentName 表示未选择 Environment，服务收到显式 null；模型选择仍走 canonical 校验。 */
  @Test
  void modelRequestDebugForwardsMissingEnvironmentAsNull() throws Exception {
    ModelSelection draftModel = new ModelSelection("model", "default");
    when(modelRequestDebugService.getModelRequestDebug(PRINCIPAL.userId(), id(1), draftModel, null))
        .thenReturn(sampleDebug());

    mockMvc
        .perform(
            post("/api/harness/builtin/threads/" + idText(1) + "/model-request-debug")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"model\":{\"modelName\":\"model\"," + "\"variant\":\"default\"}}"))
        .andExpect(status().isOk());

    verify(modelRequestDebugService)
        .getModelRequestDebug(PRINCIPAL.userId(), id(1), draftModel, null);
    verifyNoInteractions(runtime);
  }

  /** 意图：摘要不可用时只返回稳定规划错误码，不发射 null 摘要字段。 */
  @Test
  void modelRequestDebugSerializesPlanningFailureWithoutSummary() throws Exception {
    ModelSelection draftModel = new ModelSelection("model", "default");
    HarnessModelRequestDebugDTO failure = sampleDebug();
    failure.setEnvironmentName("env-c");
    failure.setPlanningError("REQUEST_PREVIEW_UNAVAILABLE");
    failure.setHistorySummary(null);
    when(modelRequestDebugService.getModelRequestDebug(
            PRINCIPAL.userId(), id(1), draftModel, "env-c"))
        .thenReturn(failure);

    mockMvc
        .perform(
            post("/api/harness/builtin/threads/" + idText(1) + "/model-request-debug")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    "{\"model\":{\"modelName\":\"model\","
                        + "\"variant\":\"default\"},\"environmentName\":\"env-c\"}"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.model.modelName").value("model"))
        .andExpect(jsonPath("$.environmentName").value("env-c"))
        .andExpect(jsonPath("$.planningError").value("REQUEST_PREVIEW_UNAVAILABLE"))
        .andExpect(jsonPath("$.historySummary").doesNotExist());
  }

  /** 意图：非法 model（空白字段）/非法 environment（含 '/'）与未知字段都在到达 Debug 服务前以 400 拒绝。 */
  @Test
  void modelRequestDebugRejectsInvalidBodyBeforeReachingTheService() throws Exception {
    mockMvc
        .perform(
            post("/api/harness/builtin/threads/" + idText(1) + "/model-request-debug")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"model\":{\"modelName\":\"," + "\"variant\":\"default\"}}"))
        .andExpect(status().isBadRequest());

    mockMvc
        .perform(
            post("/api/harness/builtin/threads/" + idText(1) + "/model-request-debug")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    "{\"model\":{\"modelName\":\"model\","
                        + "\"variant\":\"default\"},\"environmentName\":\"bad/name\"}"))
        .andExpect(status().isBadRequest());

    mockMvc
        .perform(
            post("/api/harness/builtin/threads/" + idText(1) + "/model-request-debug")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    "{\"model\":{\"modelName\":\"model\","
                        + "\"variant\":\"default\"},\"bogus\":1}"))
        .andExpect(status().isBadRequest());

    verifyNoInteractions(modelRequestDebugService);
    verifyNoInteractions(runtime);
  }

  /** 意图：非法 threadId 在到达 Debug 服务前以 400 拒绝，不产生任何查询副作用。 */
  @Test
  void modelRequestDebugRejectsMalformedThreadId() throws Exception {
    mockMvc
        .perform(
            post("/api/harness/builtin/threads/not-a-uuid/model-request-debug")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"model\":{\"modelName\":\"model\"," + "\"variant\":\"default\"}}"))
        .andExpect(status().isBadRequest());

    verifyNoInteractions(modelRequestDebugService);
    verifyNoInteractions(runtime);
  }

  /** 最小合法 Debug 投影：覆盖 required-nullable 与结构摘要。 */
  private static HarnessModelRequestDebugDTO sampleDebug() {
    HarnessModelRequestDebugDTO debug = new HarnessModelRequestDebugDTO();
    debug.setGeneratedAt(Instant.parse("2026-08-17T00:00:00Z"));
    HarnessModelSelectionDTO model = new HarnessModelSelectionDTO();
    model.setModelName("model");
    model.setVariant("default");
    debug.setModel(model);
    debug.setEnvironmentName(null);
    debug.setPlanningError(null);
    debug.setHistorySummary(
        JsonValues.readTree("{\"messages\":[{\"role\":\"USER\",\"contentCount\":1}]}"));
    return debug;
  }
}
