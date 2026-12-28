package fun.fengwk.kkstudio.web;

import static fun.fengwk.kkstudio.platformtest.harness.HarnessRuntimeTestFixtures.jsonObject;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.jackson.autoconfigure.JacksonAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitKind;
import fun.fengwk.kkstudio.platform.catalog.dto.HarnessExecutionSelectionDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.ModelConfigDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.ModelVariantDTO;
import fun.fengwk.kkstudio.platform.catalog.model.ModelRuntimeConfigParser;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessBranchSettingsDTO;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessExecutionExitDTO;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessJobCancelDTO;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessModelOverrideDTO;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessThreadCompactDTO;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessThreadCompactResultDTO;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessThreadSnapshotDTO;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessThreadStopDTO;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessThreadYoloUpdateDTO;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessToolApprovalDTO;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessToolInputDTO;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessTurnReceiptDTO;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessTurnSubmissionDTO;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessUserMessageContentDTO;
import fun.fengwk.kkstudio.platform.harness.dto.InteractionDTO;
import fun.fengwk.kkstudio.platform.settings.dto.SystemSettingsBackendNetworkDTO;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 验证 Spring Boot 管理并经过 {@link StrictJacksonConfiguration} 定制的 {@link JsonMapper} wire 行为。 */
class StrictJacksonConfigurationTest {

  private final ApplicationContextRunner runner =
      new ApplicationContextRunner()
          .withConfiguration(AutoConfigurations.of(JacksonAutoConfiguration.class))
          .withUserConfiguration(StrictJacksonConfiguration.class);

  /** 共享 mapper 与 HTTP 派生 mapper 均以毫秒整数读写 Instant，包含负值和非整秒。 */
  @Test
  void instantUsesEpochMillisecondsInBothMappers() {
    runner.run(
        context -> {
          JsonMapper shared = context.getBean(JsonMapper.class);
          for (JsonMapper mapper :
              List.of(shared, HttpBoundaryConfiguration.strictHttpMapper(shared))) {
            for (long millis : new long[] {1772366400123L, 123L, -123L}) {
              Instant instant = Instant.ofEpochMilli(millis);
              assertEquals(Long.toString(millis), mapper.writeValueAsString(instant));
              assertEquals(instant, mapper.readValue(Long.toString(millis), Instant.class));
            }
          }
        });
  }

  /** 测试意图：验证可选字段为 null 时默认省略，且存在非 null 可选字段时按 DTO 声明顺序输出。 */
  @Test
  void shouldOmitNullFieldsAndPreserveDeclarationOrderForAgentModelVariant() {
    runner.run(
        context -> {
          JsonMapper mapper = context.getBean(JsonMapper.class);

          ModelVariantDTO variantOnlyId = new ModelVariantDTO();
          variantOnlyId.setId("standard");
          assertEquals("{\"id\":\"standard\"}", mapper.writeValueAsString(variantOnlyId));

          ModelVariantDTO variantWithReasoning = new ModelVariantDTO();
          variantWithReasoning.setId("standard");
          variantWithReasoning.setReasoningEffort("low");
          assertEquals(
              "{\"id\":\"standard\",\"reasoningEffort\":\"low\"}",
              mapper.writeValueAsString(variantWithReasoning));
        });
  }

  /** 测试意图：验证禁用字母排序保留外层与嵌套 DTO 声明顺序。 */
  @Test
  void shouldPreserveDeclarationOrderAndHonorExplicitAlwaysInclude() {
    runner.run(
        context -> {
          JsonMapper mapper = context.getBean(JsonMapper.class);

          HarnessExecutionSelectionDTO execution = new HarnessExecutionSelectionDTO();
          execution.setDriver("builtin");
          ObjectNode settingsMap = jsonObject();
          settingsMap.put("modelId", "00000000-0000-0000-0000-0000000000aa");
          settingsMap.put("variant", "default");
          execution.setSettings(settingsMap);

          HarnessBranchSettingsDTO settings = new HarnessBranchSettingsDTO();
          settings.setAgentId("00000000-0000-0000-0000-0000000000cc");
          settings.setAgentName("code-assistant");
          settings.setDriver("builtin");
          settings.setExecution(execution);

          String expected =
              "{\"agentId\":\"00000000-0000-0000-0000-0000000000cc\","
                  + "\"agentName\":\"code-assistant\",\"driver\":\"builtin\",\"execution\":{"
                  + "\"driver\":\"builtin\","
                  + "\"settings\":{\"modelId\":\"00000000-0000-0000-0000-0000000000aa\",\"variant\":\"default\"},"
                  + "\"modelName\":null},"
                  + "\"modelName\":null,\"variant\":null}";
          assertEquals(expected, mapper.writeValueAsString(settings));
          assertEquals(
              "code-assistant",
              mapper.readValue(expected, HarnessBranchSettingsDTO.class).getAgentName());
        });
  }

  /** Driver settings 中的 null 与键的缺失不同，嵌套对象也不能被响应 mapper 裁剪。 */
  @Test
  void preservesNullsInsideExecutionSettings() {
    runner.run(
        context -> {
          JsonMapper mapper = context.getBean(JsonMapper.class);
          ObjectNode nested = jsonObject();
          nested.putNull("optional");
          ObjectNode values = jsonObject();
          values.putNull("variant");
          values.set("nested", nested);
          HarnessExecutionSelectionDTO execution = new HarnessExecutionSelectionDTO();
          execution.setDriver("custom");
          execution.setSettings(values);
          assertEquals(
              "{\"driver\":\"custom\",\"settings\":{\"variant\":null,\"nested\":{\"optional\":null}},"
                  + "\"modelName\":null}",
              mapper.writeValueAsString(execution));
        });
  }

  /**
   * Turn submission carries a nullable Driver-discriminated override and typed user content;
   * idempotency comes from a header.
   */
  @Test
  void shouldDeserializeTurnSubmissionWireShapeWithNullableModelOverride() {
    runner.run(
        context -> {
          JsonMapper mapper =
              HttpBoundaryConfiguration.strictHttpMapper(context.getBean(JsonMapper.class));
          String requestJson =
              "{\"expectedHeadEntryId\":\"00000000-0000-0000-0000-000000000001\","
                  + "\"agentId\":\"00000000-0000-0000-0000-000000000002\","
                  + "\"modelOverride\":null,\"controlId\":null,"
                  + "\"contents\":[{\"type\":\"TEXT\",\"text\":\"hello\"}]}";

          HarnessTurnSubmissionDTO dto =
              mapper.readValue(requestJson, HarnessTurnSubmissionDTO.class);

          assertEquals("00000000-0000-0000-0000-000000000001", dto.expectedHeadEntryId());
          assertEquals("00000000-0000-0000-0000-000000000002", dto.agentId());
          assertNull(dto.modelOverride());
          assertNull(dto.controlId());

          HarnessTurnSubmissionDTO builtin =
              mapper.readValue(
                  "{\"modelOverride\":{\"type\":\"BUILTIN\",\"modelId\":\"00000000-0000-0000-0000-0000000000ab\"},"
                      + "\"contents\":[{\"type\":\"TEXT\",\"text\":\"hello\"}]}",
                  HarnessTurnSubmissionDTO.class);
          assertEquals(
              new HarnessModelOverrideDTO.BuiltinDTO("00000000-0000-0000-0000-0000000000ab", null),
              builtin.modelOverride());
          HarnessTurnSubmissionDTO local =
              mapper.readValue(
                  "{\"modelOverride\":{\"type\":\"LOCAL\",\"effort\":\"high\"},"
                      + "\"contents\":[{\"type\":\"TEXT\",\"text\":\"hello\"}]}",
                  HarnessTurnSubmissionDTO.class);
          assertEquals(new HarnessModelOverrideDTO.LocalDTO(null, "high"), local.modelOverride());
          assertThrows(
              JacksonException.class,
              () ->
                  mapper.readValue(
                      "{\"modelOverride\":{\"type\":\"UNKNOWN\"},"
                          + "\"contents\":[{\"type\":\"TEXT\",\"text\":\"hello\"}]}",
                      HarnessTurnSubmissionDTO.class));
          assertEquals(
              "hello", ((HarnessUserMessageContentDTO.TextDTO) dto.contents().getFirst()).text());
          assertThrows(
              JacksonException.class,
              () ->
                  mapper.readValue(
                      requestJson.replace("\"contents\"", "\"unknown\":true,\"contents\""),
                      HarnessTurnSubmissionDTO.class));
        });
  }

  @Test
  void controlIdentifierRequestsUseControlIdAndRejectLegacyTurnId() {
    runner.run(
        context -> {
          JsonMapper mapper =
              HttpBoundaryConfiguration.strictHttpMapper(context.getBean(JsonMapper.class));
          String control = "00000000-0000-0000-0000-000000000501";
          String other = "00000000-0000-0000-0000-000000000502";
          record ControlRequest(Class<?> type, String json) {}
          List<ControlRequest> cases =
              List.of(
                  new ControlRequest(
                      HarnessTurnSubmissionDTO.class,
                      "{\"controlId\":\""
                          + control
                          + "\",\"contents\":[{\"type\":\"TEXT\",\"text\":\"hello\"}]}"),
                  new ControlRequest(
                      HarnessThreadCompactDTO.class, "{\"controlId\":\"" + control + "\"}"),
                  new ControlRequest(
                      HarnessThreadStopDTO.class,
                      "{\"controlId\":\""
                          + control
                          + "\",\"stopRequestId\":\""
                          + other
                          + "\",\"expectedVersion\":\"1\"}"),
                  new ControlRequest(
                      HarnessThreadYoloUpdateDTO.class,
                      "{\"controlId\":\"" + control + "\",\"yoloEnabled\":true}"),
                  new ControlRequest(
                      HarnessJobCancelDTO.class, "{\"controlId\":\"" + control + "\"}"),
                  new ControlRequest(
                      HarnessToolApprovalDTO.class,
                      "{\"controlId\":\""
                          + control
                          + "\",\"decision\":\"ALLOW\",\"decisionId\":\""
                          + other
                          + "\"}"),
                  new ControlRequest(
                      HarnessToolInputDTO.class,
                      "{\"type\":\"ANSWER\",\"controlId\":\""
                          + control
                          + "\",\"submissionId\":\""
                          + other
                          + "\",\"questionId\":\""
                          + other
                          + "\",\"answers\":[[\"a\"]]}"),
                  new ControlRequest(
                      HarnessToolInputDTO.class,
                      "{\"type\":\"DECLINE\",\"controlId\":\""
                          + control
                          + "\",\"submissionId\":\""
                          + other
                          + "\"}"));

          for (ControlRequest c : cases) {
            Object parsed = mapper.readValue(c.json(), c.type());
            JsonNode serialized = mapper.readTree(mapper.writeValueAsString(parsed));
            assertEquals(control, serialized.path("controlId").asString());
            assertFalse(serialized.has("turnId"));

            String legacyOnly =
                c.json()
                    .replace("\"controlId\":\"" + control + "\"", "\"turnId\":\"" + control + "\"");
            String both =
                c.json()
                    .replace(
                        "\"controlId\":\"" + control + "\"",
                        "\"controlId\":\"" + control + "\",\"turnId\":\"" + other + "\"");
            assertNotEquals(c.json(), legacyOnly);
            assertNotEquals(c.json(), both);
            assertThrows(JacksonException.class, () -> mapper.readValue(legacyOnly, c.type()));
            assertThrows(JacksonException.class, () -> mapper.readValue(both, c.type()));
          }
        });
  }

  @Test
  void controlIdentifierResponsesKeepControlRunAndEntryIdsDistinct() {
    runner.run(
        context -> {
          JsonMapper mapper = context.getBean(JsonMapper.class);
          String control = "00000000-0000-0000-0000-000000000501";
          String run = "00000000-0000-0000-0000-000000000601";
          String entry = "00000000-0000-0000-0000-000000000701";

          var question =
              new InteractionDTO.LocalQuestion(
                  "00000000-0000-0000-0000-000000000801",
                  "00000000-0000-0000-0000-000000000802",
                  "00000000-0000-0000-0000-000000000803",
                  "00000000-0000-0000-0000-000000000804",
                  "00000000-0000-0000-0000-000000000805",
                  control,
                  run,
                  "q-1",
                  InteractionDTO.LocalQuestion.AnswerStatus.UNANSWERED,
                  null,
                  "{}",
                  Instant.ofEpochMilli(1L));
          String questionJson = mapper.writerFor(InteractionDTO.class).writeValueAsString(question);
          JsonNode questionNode = mapper.readTree(questionJson);
          assertEquals(control, questionNode.path("controlId").asString());
          assertEquals(run, questionNode.path("runId").asString());
          assertNotEquals(
              questionNode.path("controlId").asString(), questionNode.path("runId").asString());
          assertFalse(questionNode.has("turnId"));
          assertEquals(question, mapper.readValue(questionJson, InteractionDTO.class));

          var receipt =
              new HarnessTurnReceiptDTO(
                  "00000000-0000-0000-0000-000000000803",
                  "00000000-0000-0000-0000-000000000802",
                  1L,
                  control);
          JsonNode receiptNode = mapper.readTree(mapper.writeValueAsString(receipt));
          assertEquals(control, receiptNode.path("controlId").asString());
          assertFalse(receiptNode.has("turnId"));
          assertEquals(
              receipt,
              mapper.readValue(mapper.writeValueAsString(receipt), HarnessTurnReceiptDTO.class));

          var exit = new HarnessExecutionExitDTO();
          exit.setExecutionId(run);
          exit.setKind(ExecutionExitKind.TOOL);
          exit.setRegisteredAt(Instant.ofEpochMilli(2L));
          exit.setControlId(control);
          exit.setExpectedVersion(3L);
          JsonNode exitNode = mapper.readTree(mapper.writeValueAsString(exit));
          assertEquals(control, exitNode.path("controlId").asString());
          assertEquals(run, exitNode.path("executionId").asString());
          assertNotEquals(
              exitNode.path("controlId").asString(), exitNode.path("executionId").asString());
          assertFalse(exitNode.has("turnId"));

          var snapshot = new HarnessThreadSnapshotDTO();
          snapshot.setActiveControlId(control);
          JsonNode snapshotNode = mapper.readTree(mapper.writeValueAsString(snapshot));
          assertEquals(control, snapshotNode.path("activeControlId").asString());
          assertFalse(snapshotNode.has("activeTurnId"));

          var compact = new HarnessThreadCompactResultDTO();
          compact.setControlId(control);
          compact.setCompactionStartEntryId(entry);
          JsonNode compactNode = mapper.readTree(mapper.writeValueAsString(compact));
          assertEquals(control, compactNode.path("controlId").asString());
          assertEquals(entry, compactNode.path("compactionStartEntryId").asString());
          assertNotEquals(
              compactNode.path("controlId").asString(),
              compactNode.path("compactionStartEntryId").asString());
          assertFalse(compactNode.has("turnId"));
          assertFalse(compactNode.has("turnStartEntryId"));
        });
  }

  /** 测试意图：验证全局默认 NON_NULL 的 content inclusion 生效，Map 中的 null 值 entry 被省略且保留顺序。 */
  @Test
  void shouldOmitNullContentInMap() {
    runner.run(
        context -> {
          JsonMapper mapper = context.getBean(JsonMapper.class);

          Map<String, Object> map = new LinkedHashMap<>();
          map.put("alpha", "val1");
          map.put("nullable", null);
          map.put("beta", 123);

          assertEquals("{\"alpha\":\"val1\",\"beta\":123}", mapper.writeValueAsString(map));
        });
  }

  /** 测试意图：生产 HTTP mapper 与 runtime parser 保留 typed pricing 的十进制精度。 */
  @Test
  void shouldPreservePricingDecimalPrecisionThroughHttpDtoAndRuntimeParser() {
    runner.run(
        context -> {
          JsonMapper httpMapper = context.getBean(JsonMapper.class);
          ModelRuntimeConfigParser parser =
              new ModelRuntimeConfigParser(JsonMapper.builder().build());
          String configJson =
              "{\"limit\":{\"context\":128000,\"output\":8192},"
                  + "\"abilities\":{\"tools\":true,\"reasoning\":true,"
                  + "\"inputModalities\":[\"TEXT\"]},"
                  + "\"pricing\":{\"base\":{\"input\":\"0.123456789012345678\","
                  + "\"output\":\"2\",\"cacheRead\":\"0\",\"cacheWrite\":\"0\","
                  + "\"cacheWriteByTtl\":{},\"reasoning\":null},\"rules\":[],\"changes\":[]},"
                  + "\"defaultVariant\":\"default\","
                  + "\"variants\":[{\"id\":\"default\",\"promptCacheRetention\":\"NONE\"}]}";
          ModelConfigDTO dto = httpMapper.readValue(configJson, ModelConfigDTO.class);
          String encoded = parser.encode(dto);
          assertTrue(encoded.contains("0.123456789012345678"), encoded);
          assertTrue(httpMapper.writeValueAsString(dto).contains("0.123456789012345678"));
          assertEquals(
              new BigDecimal("0.123456789012345678"),
              parser.parse(encoded).pricing().base().input());
        });
  }

  /** 测试意图：验证严格重复键检测仍然生效，解析包含重复 key 的 JSON 时拒绝。 */
  @Test
  void shouldRejectDuplicateKeys() {
    runner.run(
        context -> {
          JsonMapper mapper = context.getBean(JsonMapper.class);
          String duplicateKeyJson = "{\"id\":\"1\",\"id\":\"2\"}";
          assertThrows(JacksonException.class, () -> mapper.readTree(duplicateKeyJson));
        });
  }

  /** 测试意图：验证 HTTP DTO 边界拒绝已从 Model Variant 契约删除的字段，而不是静默丢弃。 */
  @Test
  void shouldRejectUnknownAgentModelVariantFields() {
    runner.run(
        context -> {
          JsonMapper mapper =
              HttpBoundaryConfiguration.strictHttpMapper(context.getBean(JsonMapper.class));

          assertThrows(
              JacksonException.class,
              () ->
                  mapper.readValue(
                      "{\"id\":\"default\",\"temperature\":0.5}", ModelVariantDTO.class));
        });
  }

  /**
   * 测试意图：真实 Jackson3 wire mapper 下 {@code protocolOptionsJson} 只接受 JSON 字符串 token。数字/布尔/对象/数组都不是
   * String，必须被拒绝而不是被默认标量强制转换吞掉（否则声明的“保留 JSON token 实际类型”约束失效）。
   */
  @Test
  void shouldRejectNonStringProtocolOptionsJsonTokens() {
    runner.run(
        context -> {
          JsonMapper mapper =
              HttpBoundaryConfiguration.strictHttpMapper(context.getBean(JsonMapper.class));

          ModelVariantDTO accepted =
              mapper.readValue(
                  "{\"id\":\"default\",\"protocolOptionsJson\":\"{}\"}", ModelVariantDTO.class);
          assertEquals("{}", accepted.getProtocolOptionsJson());

          for (String token : List.of("123", "1.5", "true", "false", "{}", "[]")) {
            String json = "{\"id\":\"default\",\"protocolOptionsJson\":" + token + "}";
            assertThrows(
                JacksonException.class,
                () -> mapper.readValue(json, ModelVariantDTO.class),
                "non-string protocolOptionsJson token must be rejected: " + token);
          }
        });
  }

  /** 测试意图：HTTP 严格 mapper 不能把网络字段的布尔/数字转换成合法主机名，同时保留 null 与空字符串语义。 */
  @Test
  void shouldRejectNonStringBackendNetworkTokensAndUnknownFields() {
    runner.run(
        context -> {
          JsonMapper mapper =
              HttpBoundaryConfiguration.strictHttpMapper(context.getBean(JsonMapper.class));
          SystemSettingsBackendNetworkDTO direct =
              mapper.readValue(
                  "{\"proxyUrl\":null,\"noProxyHosts\":\"\"}",
                  SystemSettingsBackendNetworkDTO.class);
          assertNull(direct.getProxyUrl());
          assertEquals("", direct.getNoProxyHosts());
          SystemSettingsBackendNetworkDTO configured =
              mapper.readValue(
                  "{\"proxyUrl\":\"http://proxy:3128\",\"noProxyHosts\":\"localhost,127.*,::1\"}",
                  SystemSettingsBackendNetworkDTO.class);
          assertEquals("http://proxy:3128", configured.getProxyUrl());
          assertEquals("localhost,127.*,::1", configured.getNoProxyHosts());
          for (String field : List.of("proxyUrl", "noProxyHosts")) {
            for (String token : List.of("123", "1.5", "true", "false", "{}", "[]")) {
              assertThrows(
                  JacksonException.class,
                  () ->
                      mapper.readValue(
                          "{\"" + field + "\":" + token + "}",
                          SystemSettingsBackendNetworkDTO.class),
                  "non-string backendNetwork token must be rejected: " + field);
            }
          }
          assertThrows(
              JacksonException.class,
              () -> mapper.readValue("{\"enabled\":true}", SystemSettingsBackendNetworkDTO.class));
        });
  }

  /** 测试意图：验证 Long/long 序列化为字符串且 Date 输出为数值时间戳。 */
  @Test
  void shouldPreserveLongToStringAndDateTimestampFeatures() {
    runner.run(
        context -> {
          JsonMapper mapper = context.getBean(JsonMapper.class);

          Date timestamp = new Date(1700000000000L);
          LongAndDateSample sample =
              new LongAndDateSample(timestamp, 123456789012345678L, 987654321098765432L);

          String expected =
              "{\"timestamp\":1700000000000,\"boxedId\":\"123456789012345678\",\"primitiveId\":\"987654321098765432\"}";
          assertEquals(expected, mapper.writeValueAsString(sample));
        });
  }

  static class LongAndDateSample {
    private final Date timestamp;
    private final Long boxedId;
    private final long primitiveId;

    LongAndDateSample(Date timestamp, Long boxedId, long primitiveId) {
      this.timestamp = timestamp;
      this.boxedId = boxedId;
      this.primitiveId = primitiveId;
    }

    public Date getTimestamp() {
      return timestamp;
    }

    public Long getBoxedId() {
      return boxedId;
    }

    public long getPrimitiveId() {
      return primitiveId;
    }
  }
}
