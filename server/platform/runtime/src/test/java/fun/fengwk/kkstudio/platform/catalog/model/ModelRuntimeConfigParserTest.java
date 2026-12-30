package fun.fengwk.kkstudio.platform.catalog.model;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import tools.jackson.core.JsonGenerator;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.SerializationContext;
import tools.jackson.databind.ValueSerializer;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.module.SimpleModule;

import fun.fengwk.kkstudio.harness.model.ModelCost;
import fun.fengwk.kkstudio.harness.model.ModelInputModality;
import fun.fengwk.kkstudio.harness.model.ModelPricing;
import fun.fengwk.kkstudio.harness.model.ModelPricing.ServiceTierMultiplier;
import fun.fengwk.kkstudio.harness.model.ModelPricing.TimeMultiplier;
import fun.fengwk.kkstudio.harness.model.ModelUsage;
import fun.fengwk.kkstudio.harness.model.ModelVariant;
import fun.fengwk.kkstudio.harness.model.ProviderProtocolOptions;
import fun.fengwk.kkstudio.harness.model.cache.PromptCacheRetention;
import fun.fengwk.kkstudio.platform.catalog.dto.ModelConfigDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.ModelPricingDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.ModelRateSetDTO;
import fun.fengwk.kkstudio.platform.catalog.model.ModelRuntimeConfigParser.ParsedAgentModelConfig;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

class ModelRuntimeConfigParserTest {

  private final ModelRuntimeConfigParser parser =
      new ModelRuntimeConfigParser(JsonMapper.builder().build());

  private ParsedAgentModelConfig parse(ModelConfigDTO config) {
    return parser.parse(parser.encode(config));
  }

  private ParsedAgentModelConfig parse(String config) {
    return parser.parse(config);
  }

  /** 独立计价入口仍校验未信任 DTO；完整配置和独立入口对缺省与非法费率一致。 */
  @Test
  void standalonePricingAndConfigUseTheSameValidation() {
    assertNull(ModelPricingCodec.parsePricing(null));
    ModelConfigDTO config = parser.decode(validConfig());
    ModelPricingDTO pricing = new ModelPricingDTO();
    config.setPricing(pricing);
    assertEquals(ModelPricingCodec.parsePricing(pricing), parse(config).pricing());

    ModelRateSetDTO base = pricing.getBase();
    base.setInput(BigDecimal.valueOf(-1));
    String direct =
        assertThrows(IllegalArgumentException.class, () -> ModelPricingCodec.parsePricing(pricing))
            .getMessage();
    assertEquals(
        direct, assertThrows(IllegalArgumentException.class, () -> parse(config)).getMessage());
  }

  /** 定价段落按完整定义解析：基础费率与 TTL 价格精确保留。 */
  @Test
  void parsesCompleteRuntimeModelWithoutTokenBasedPriceInference() {
    var parsed = parse(validConfig());

    assertEquals(128000L, parsed.contextWindow());
    assertEquals(8192L, parsed.maxOutputTokens());
    assertEquals(
        Set.of(ModelInputModality.TEXT, ModelInputModality.IMAGE), parsed.inputModalities());
    assertTrue(parsed.tools());
    assertTrue(parsed.reasoning());
    assertEquals("quality", parsed.defaultVariant());
    assertEquals(
        List.of(new ModelVariant("quality", "high", PromptCacheRetention.SHORT, null)),
        parsed.variants());
    var pricing = parsed.pricing();
    assertEquals(new BigDecimal("1.1"), pricing.base().input());
    assertEquals(new BigDecimal("2.2"), pricing.base().output());
    assertEquals(new BigDecimal("0.3"), pricing.base().cacheRead());
    assertEquals(new BigDecimal("0.4"), pricing.base().cacheWrite());
    assertEquals(new BigDecimal("0.5"), pricing.base().cacheWriteByTtl().get(300L));
    assertFalse(pricing.base().cacheWriteByTtl().containsKey(3600L));
    assertEquals(new BigDecimal("3.6"), pricing.base().reasoning());
    assertEquals(List.of(), pricing.rules());
    assertEquals(List.of(), pricing.changes());
  }

  /** 缺省普通写价在存在 TTL 分价时保留为未知，不归一成零并改变不可归属写入的账单。 */
  @Test
  void preservesMissingOrdinaryWriteRateWhenTtlRatesExist() {
    String config =
        configWithPricing(
            "{\"base\":{\"cacheWriteByTtl\":{\"300\":\"2\"}}," + "\"rules\":[],\"changes\":[]}");

    ModelConfigDTO decoded = parser.decode(config);
    String encoded = parser.encode(decoded);
    var parsed = parse(encoded);

    assertNull(parsed.pricing().base().cacheWrite());
    assertEquals(new BigDecimal("2"), parsed.pricing().base().cacheWriteByTtl().get(300L));
    assertTrue(encoded.contains("\"cacheWriteByTtl\":{\"300\":\"2\"}"), encoded);
  }

  /** JSON 中单个 TTL 的 null 在所有费率位置都报告字段错误，不进入领域映射。 */
  @Test
  void rejectsNullRatesByTtlWithFieldPath() {
    String ttlRates = "\"cacheWriteByTtl\":{\"300\":null}";
    assertInvalid(
        configWithPricing("{\"base\":{" + ttlRates + "}}"),
        "config.pricing.base.cacheWriteByTtl.300 is required");
    assertInvalid(
        configWithPricing("{\"changes\":[{\"from\":\"2027-01-01\",\"base\":{" + ttlRates + "}}]}"),
        "config.pricing.changes[0].base.cacheWriteByTtl.300 is required");
    assertInvalid(
        configWithPricing(
            "{\"rules\":[{\"type\":\"input_token_range\",\"minInputTokens\":0," + ttlRates + "}]}"),
        "config.pricing.rules[0].cacheWriteByTtl.300 is required");
  }

  /** 类型化 DTO 来回往返：decode -> encode -> parse 得到相同的 runtime 快照。 */
  @Test
  void decodeThenEncodeRoundTripsEveryTypedConfigField() {
    ModelConfigDTO decoded = parser.decode(validConfig());
    String encoded = parser.encode(decoded);
    var parsed = parse(encoded);
    assertEquals(new BigDecimal("1.1"), parsed.pricing().base().input());
    assertEquals("quality", parsed.defaultVariant());
    assertEquals(
        List.of(new ModelVariant("quality", "high", PromptCacheRetention.SHORT, null)),
        parsed.variants());
  }

  @Test
  void defaultsSystemMessageAndEffortCapabilitiesFalseAndRoundTripsEnabledValues() {
    assertFalse(parse(configWithoutPricing()).midConversationSystemMessages());
    assertFalse(parse(configWithoutPricing()).messageLevelEffort());
    String enabled =
        configWithoutPricing()
            .replace(
                "\"reasoning\":true,",
                "\"reasoning\":true,\"midConversationSystemMessages\":true,"
                    + "\"messageLevelEffort\":true,");

    var parsed = parse(enabled);
    assertTrue(parsed.midConversationSystemMessages());
    assertTrue(parsed.messageLevelEffort());
    String encoded = parser.encode(parser.decode(enabled));
    assertTrue(encoded.contains("\"midConversationSystemMessages\":true"));
    assertTrue(encoded.contains("\"messageLevelEffort\":true"));
  }

  /** 范围费率的 TTL map 与 reasoning 存在性语义跨 config decode/encode 保留。 */
  @Test
  void parsesRangeFeesAndPreservesExplicitNullAndEmptyTtlMap() {
    String config =
        validConfig()
            .replace(
                "\"rules\":[],\"changes\":[]",
                "\"rules\":[{\"type\":\"input_token_range\","
                    + "\"maxInputTokensExclusive\":300000,\"cacheRead\":\"0.25\","
                    + "\"cacheWriteByTtl\":{},\"reasoning\":null},"
                    + "{\"type\":\"service_tier_multiplier\",\"serviceTier\":\"priority\","
                    + "\"factor\":\"1.5\",\"inputFactor\":\"2\"}],"
                    + "\"changes\":[{\"from\":\"2027-01-01\",\"base\":{"
                    + "\"input\":\"4\",\"output\":\"8\",\"cacheRead\":\"0\","
                    + "\"cacheWrite\":\"1\"},\"rules\":[]}]");

    var parsed = parse(config);
    var range = (ModelPricing.InputTokenRange) parsed.pricing().rules().getFirst();
    assertEquals(0, range.minInputTokens());
    assertEquals(300000, range.maxInputTokensExclusive());
    assertEquals(new BigDecimal("0.25"), range.cacheRead());
    assertTrue(range.cacheWriteByTtlSpecified());
    assertEquals(Map.of(), range.cacheWriteByTtl());
    assertTrue(range.reasoningSpecified());
    assertNull(range.reasoning());
    assertEquals(LocalDate.parse("2027-01-01"), parsed.pricing().changes().getFirst().from());

    String encoded = parser.encode(parser.decode(config));
    assertTrue(encoded.contains("\"cacheWriteByTtl\":{}"), encoded);
    assertTrue(encoded.contains("\"reasoning\":null"), encoded);
    var roundTripRange = (ModelPricing.InputTokenRange) parse(encoded).pricing().rules().getFirst();
    assertTrue(roundTripRange.cacheWriteByTtlSpecified());
    assertTrue(roundTripRange.reasoningSpecified());
  }

  /** Date changes select complete definitions from a unique inclusive UTC date. */
  @Test
  void selectsCompleteDefinitionsByUniqueUtcDate() {
    String change =
        "\"changes\":[{\"from\":\"2027-01-01\",\"base\":{\"input\":\"2\","
            + "\"output\":\"3\"},\"rules\":[]}]";
    String config = validConfig().replace("\"rules\":[],\"changes\":[]", "\"rules\":[]," + change);
    assertEquals(
        LocalDate.parse("2027-01-01"), parse(config).pricing().changes().getFirst().from());
    assertTrue(parser.encode(parser.decode(config)).contains("\"from\":\"2027-01-01\""));

    assertInvalid(
        validConfig()
            .replace(
                "\"rules\":[],\"changes\":[]",
                "\"rules\":[],\"changes\":["
                    + "{\"from\":\"2027-01-01\",\"base\":{},\"rules\":[]},"
                    + "{\"from\":\"2027-01-01\",\"base\":{},\"rules\":[]}]"),
        "changes.from dates must be unique");
  }

  /**
   * Each actual service tier may have one typed factor rule, with per-fee factors overriding the
   * default.
   */
  @Test
  void parsesServiceTierFactors() {
    String config =
        validConfig()
            .replace(
                "\"rules\":[],\"changes\":[]",
                "\"rules\":[{\"type\":\"service_tier_multiplier\","
                    + "\"serviceTier\":\"priority\",\"factor\":\"1.5\","
                    + "\"inputFactor\":\"2\"}],\"changes\":[]");

    var rule = (ServiceTierMultiplier) parse(config).pricing().rules().getFirst();
    assertEquals("priority", rule.serviceTier());
    assertEquals(new BigDecimal("1.5"), rule.factors().factor());
    assertEquals(new BigDecimal("2"), rule.factors().inputFactor());

    assertInvalid(
        validConfig()
            .replace(
                "\"rules\":[],\"changes\":[]",
                "\"rules\":[{\"type\":\"service_tier_multiplier\","
                    + "\"serviceTier\":\"priority\",\"factor\":\"1.5\"},"
                    + "{\"type\":\"service_tier_multiplier\","
                    + "\"serviceTier\":\"priority\",\"factor\":\"2\"}],\"changes\":[]"),
        "service tier rules must be unique");
  }

  /** The typed time group uses minute bounds and preserves the 24:00 exclusive endpoint. */
  @Test
  void acceptsAllDayAndEndOfDayTimeWindows() {
    String allDay = configWithTime("00:00", "24:00");
    var allDayTime = (TimeMultiplier) parse(allDay).pricing().rules().getFirst();
    assertEquals(0, allDayTime.startMinuteOfDay());
    assertEquals(1440, allDayTime.endMinuteOfDay());
    assertTrue(parser.encode(parser.decode(allDay)).contains("\"end\":\"24:00\""));

    String late = configWithTime("22:00", "24:00");
    var lateTime = (TimeMultiplier) parse(late).pricing().rules().getFirst();
    assertEquals(1320, lateTime.startMinuteOfDay());
    assertEquals(1440, lateTime.endMinuteOfDay());
  }

  /** Time windows reject invalid endpoints and overlap only within shared weekdays. */
  @Test
  void rejectsInvalidAndOverlappingTimeWindows() {
    assertInvalid(configWithTime("24:00", "24:00"), ".start must be HH:mm");
    assertInvalid(configWithTime("00:00", "00:00"), "time end must be after start");
    String overlaps =
        validConfig()
            .replace(
                "\"rules\":[],\"changes\":[]",
                "\"rules\":[{\"type\":\"time_multiplier\",\"start\":\"01:00\","
                    + "\"end\":\"03:00\",\"timezone\":\"UTC\",\"weekdays\":[1],\"factor\":\"2\"},"
                    + "{\"type\":\"time_multiplier\",\"start\":\"02:00\","
                    + "\"end\":\"04:00\",\"timezone\":\"UTC\",\"weekdays\":[1],\"factor\":\"3\"}],"
                    + "\"changes\":[]");
    IllegalArgumentException error =
        assertThrows(IllegalArgumentException.class, () -> parse(overlaps));
    assertEquals(
        "invalid agent model: config.pricing is invalid: time rules must not overlap on a weekday",
        error.getMessage());
  }

  private String configWithTime(String start, String end) {
    return validConfig()
        .replace(
            "\"rules\":[],\"changes\":[]",
            "\"rules\":[{\"type\":\"time_multiplier\",\"start\":\""
                + start
                + "\",\"end\":\""
                + end
                + "\",\"timezone\":\"UTC\",\"weekdays\":[1],\"factor\":\"2\"}],"
                + "\"changes\":[]");
  }

  /** off 是显式关闭语义，绝不与 null（协议默认）静默映射。 */
  @Test
  void keepsOffReasoningEffortAsExplicitDisable() {
    String config =
        validConfig().replace("\"reasoningEffort\":\"high\"", "\"reasoningEffort\":\"off\"");
    var parsed = parse(config);
    assertEquals("off", parsed.variants().get(0).reasoningEffort());
    assertTrue(parsed.variants().get(0).reasoningOff());
  }

  @Test
  void stripsUnicodeWhitespaceBeforeCheckingReasoningEffortLength() {
    String effort = "xH".repeat(32);
    String config =
        validConfig()
            .replace(
                "\"reasoningEffort\":\"high\"",
                "\"reasoningEffort\":\"\u3000" + effort + "\u3000\"");
    ModelConfigDTO decoded = parser.decode(config);
    assertEquals(effort, decoded.getVariants().getFirst().getReasoningEffort());
    assertEquals(effort, parse(parser.encode(decoded)).variants().getFirst().reasoningEffort());
  }

  @Test
  void normalizesUnicodeBoundariesWithoutChangingOffCase() {
    for (String effort : List.of("off", "OFF")) {
      String config =
          validConfig()
              .replace(
                  "\"reasoningEffort\":\"high\"",
                  "\"reasoningEffort\":\"\u3000" + effort + "\u3000\"");
      ModelConfigDTO decoded = parser.decode(config);
      assertEquals(effort, decoded.getVariants().getFirst().getReasoningEffort());
      var variant = parse(parser.encode(decoded)).variants().getFirst();
      assertEquals(effort, variant.reasoningEffort());
      assertEquals("off".equals(effort), variant.reasoningOff());
    }
    assertInvalid(
        validConfig().replace("\"reasoningEffort\":\"high\"", "\"reasoningEffort\":\"\u3000\""),
        "reasoningEffort must not be blank");
  }

  /** 厂商自定义 reasoningEffort（如 MAX, xHigh）被正常解析、只去除首尾空白并原样保留大小写，在 round-trip 中保持不变。 */
  @Test
  void acceptsAndRoundTripsCustomReasoningEffort() {
    String maxConfig =
        validConfig().replace("\"reasoningEffort\":\"high\"", "\"reasoningEffort\":\"  MAX \"");
    var parsedMax = parse(maxConfig);
    assertEquals("MAX", parsedMax.variants().get(0).reasoningEffort());

    String xhighConfig =
        validConfig().replace("\"reasoningEffort\":\"high\"", "\"reasoningEffort\":\"xHigh\"");
    ModelConfigDTO decoded = parser.decode(xhighConfig);
    assertEquals("xHigh", decoded.getVariants().get(0).getReasoningEffort());
    String reencoded = parser.encode(decoded);
    var parsedXhigh = parse(reencoded);
    assertEquals("xHigh", parsedXhigh.variants().get(0).reasoningEffort());
  }

  /** 手工配置的 reasoningEffort 大小写是厂商原生值：HIGH/high 混合大小写在 decode→encode→parse 后原样保留。 */
  @Test
  void preservesReasoningEffortCaseAcrossConfigRoundTrip() {
    for (String effort : List.of("HIGH", "high", "HiGh")) {
      String config =
          validConfig()
              .replace("\"reasoningEffort\":\"high\"", "\"reasoningEffort\":\"" + effort + "\"");
      ModelConfigDTO decoded = parser.decode(config);
      assertEquals(effort, decoded.getVariants().get(0).getReasoningEffort());
      String encoded = parser.encode(decoded);
      assertEquals(effort, parser.decode(encoded).getVariants().get(0).getReasoningEffort());
      assertEquals(effort, parse(encoded).variants().get(0).reasoningEffort());
    }
  }

  /** 未声明 reasoningEffort 的 variant 保持 null，与显式 off 是不同语义；未声明原生选项等价于空 object。 */
  @Test
  void keepsAbsentReasoningEffortAsProtocolDefault() {
    String config = validConfig().replace(",\"reasoningEffort\":\"high\"", "");
    var parsed = parse(config);
    assertEquals(
        new ModelVariant("quality", null, PromptCacheRetention.SHORT, null),
        parsed.variants().get(0));
    assertFalse(parsed.variants().get(0).reasoningOff());
    assertTrue(parsed.variants().get(0).protocolOptions().isEmpty());
    assertEquals(ProviderProtocolOptions.EMPTY, parsed.variants().get(0).protocolOptions());
  }

  /**
   * 厂商原生协议选项必须经 public config API 无损往返并进入 runtime variant：decode → encode → parse 后仍是同一 canonical
   * object，且协议编码器读到的选项包含全部厂商字段。
   */
  @Test
  void roundTripsProtocolOptionsFromApiConfigIntoRuntimeVariant() {
    String config = withProtocolOptions(validConfig(), PROTOCOL_OPTIONS_JSON);
    ModelVariant expected =
        new ModelVariant(
            "quality",
            "high",
            PromptCacheRetention.SHORT,
            new ProviderProtocolOptions(PROTOCOL_OPTIONS_JSON));

    ParsedAgentModelConfig parsed = parse(config);
    assertEquals(List.of(expected), parsed.variants());
    assertEquals(PROTOCOL_OPTIONS_JSON, parsed.variants().get(0).protocolOptions().canonicalJson());

    ModelConfigDTO decoded = parser.decode(config);
    assertEquals(PROTOCOL_OPTIONS_JSON, decoded.getVariants().get(0).getProtocolOptionsJson());

    String encoded = parser.encode(decoded);
    ParsedAgentModelConfig reparsed = parse(encoded);
    assertEquals(List.of(expected), reparsed.variants());
    assertEquals(encoded, parser.encode(parser.decode(encoded)));
  }

  /** 校验后的原文与运行时 canonical 值各自保留，多个 variant 不得串用选项。 */
  @Test
  void preservesRawOptionsAndAssociatesCanonicalOptionsWithEachVariant() {
    String config =
        validConfig()
            .replace(
                VARIANT_JSON,
                "\"variants\":[{\"id\":\"quality\",\"promptCacheRetention\":\"SHORT\",\"protocolOptionsJson\":"
                    + "\"  { \\\"n\\\":1.100 }  \"},{\"id\":\"fast\",\"promptCacheRetention\":\"NONE\","
                    + "\"protocolOptionsJson\":\"{\\\"n\\\":1e-324}\"}],");
    ModelConfigDTO dto = parser.decode(config);
    assertEquals("{ \"n\":1.100 }", dto.getVariants().get(0).getProtocolOptionsJson());
    var fromDto = parse(dto).variants();
    var fromJson = parse(config).variants();
    assertEquals(fromDto, fromJson);
    assertEquals("{\"n\":1.1}", fromDto.get(0).protocolOptions().canonicalJson());
    assertEquals(
        new BigDecimal("1e-324"),
        fromDto.get(1).protocolOptions().copyOptions().path("n").decimalValue());
  }

  /** 选项校验仍早于默认 variant 和定价校验，且不得泄露原文。 */
  @Test
  void reportsOptionsBeforeLaterValidationFailures() {
    ModelConfigDTO dto = parser.decode(validConfig());
    dto.getVariants().get(0).setProtocolOptionsJson("{\"secret\":1,\"secret\":2}");
    dto.setDefaultVariant("missing");
    IllegalArgumentException error = assertThrows(IllegalArgumentException.class, () -> parse(dto));
    assertEquals(
        "invalid agent model: config.variants[0].protocolOptionsJson is invalid",
        error.getMessage());
    assertNull(error.getCause());
  }

  /** HTTP 使用的普通 mapper 也只能收取真正的 JSON string token；校验后可存回 config 并作为 string 响应。 */
  @Test
  void acceptsOnlyStringTokenAtHttpDtoBoundary() throws Exception {
    ObjectMapper httpMapper = JsonMapper.builder().build();
    String options =
        "{\"n\":9007199254740993,\"nested\":{\"ratio\":0.12345678901234567890123456789}}";
    ModelConfigDTO request =
        httpMapper.readValue(withProtocolOptions(validConfig(), options), ModelConfigDTO.class);
    String persisted = parser.encode(request);
    ModelConfigDTO response = parser.decode(persisted);
    String responseJson = httpMapper.writeValueAsString(response);
    assertEquals(
        options,
        httpMapper
            .readTree(responseJson)
            .path("variants")
            .get(0)
            .path("protocolOptionsJson")
            .textValue());
    assertEquals(
        options,
        httpMapper
            .readValue(responseJson, ModelConfigDTO.class)
            .getVariants()
            .get(0)
            .getProtocolOptionsJson());

    Exception secret =
        assertThrows(
            Exception.class,
            () ->
                httpMapper.readValue(
                    withProtocolOptionsToken(validConfig(), "{\"secret-option-value\":1}"),
                    ModelConfigDTO.class));
    assertFalse(secret.getMessage().contains("secret-option-value"));
  }

  /** null、空白与显式空对象均落到相同的 runtime 默认值和持久化文本。 */
  @Test
  void normalizesEmptyOptionsToEmptyObject() {
    for (String text : List.of("null", "\"\"", "\"  \"", "\"{}\"")) {
      String config = withProtocolOptionsToken(validConfig(), text);
      assertEquals("{}", parser.decode(config).getVariants().get(0).getProtocolOptionsJson());
      assertEquals(
          ProviderProtocolOptions.EMPTY, parse(config).variants().get(0).protocolOptions());
    }
  }

  /** 按原生 JSON 的 UTF-8 字节计数；恰好达到上限可保存，多字节字符造成的溢出必须拒绝。 */
  @Test
  void enforcesProtocolOptionsUtf8Boundary() {
    String exact = "{\"x\":\"" + "a".repeat(ProviderProtocolOptions.MAX_UTF8_BYTES - 8) + "\"}";
    assertEquals(
        exact,
        parser
            .decode(withProtocolOptions(validConfig(), exact))
            .getVariants()
            .get(0)
            .getProtocolOptionsJson());
    String multiByte = "{\"x\":\"" + "测".repeat(22000) + "\"}";
    IllegalArgumentException error =
        assertThrows(
            IllegalArgumentException.class,
            () -> parser.decode(withProtocolOptions(validConfig(), multiByte)));
    assertTrue(error.getMessage().contains("must not exceed"));
    assertFalse(error.getMessage().contains("测"));
    assertEquals(null, error.getCause());
  }

  /** 原生协议选项同样受严格约束：非 object、对象内重复键、trailing token 与超限 payload 都必须明确失败，且错误消息绝不回显 选项内容。 */
  @Test
  void rejectsInvalidProtocolOptionsWithoutEchoingPayload() {
    assertInvalid(withProtocolOptions(validConfig(), "[{\"a\":1}]"), ".protocolOptionsJson");
    assertInvalid(withProtocolOptions(validConfig(), "\"not-an-object\""), ".protocolOptionsJson");
    assertInvalid(withProtocolOptions(validConfig(), "{\"a\":1,\"a\":2}"), "protocolOptionsJson");
    assertInvalid(withProtocolOptions(validConfig(), "{} true"), "protocolOptionsJson");
    for (String token : List.of("1", "false", "{}", "[]")) {
      assertInvalid(withProtocolOptionsToken(validConfig(), token), ".protocolOptionsJson");
    }
    assertInvalid(
        withProtocolOptionsToken(validConfig(), "{\"protocolOptions\":{\"x\":1}}"),
        "protocolOptions");

    String marker = "top-secret-marker";
    IllegalArgumentException oversized =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                parse(
                    withProtocolOptions(
                        validConfig(),
                        "{\"a\":\""
                            + marker
                            + "b".repeat(ProviderProtocolOptions.MAX_UTF8_BYTES)
                            + "\"}")));
    assertTrue(oversized.getMessage().contains("must not exceed"), oversized.getMessage());
    assertFalse(oversized.getMessage().contains(marker), oversized.getMessage());

    IllegalArgumentException malformed =
        assertThrows(
            IllegalArgumentException.class,
            () -> parse(withProtocolOptions(validConfig(), "{\"a\":\"" + marker + "\"} {}")));
    assertFalse(malformed.getMessage().contains(marker), malformed.getMessage());
    assertEquals(null, malformed.getCause());
  }

  /** 程序化构造的 DTO 也必须走同一严格校验。 */
  @Test
  void rejectsMalformedProtocolOptionsFromTypedConfig() {
    ModelConfigDTO config = parser.decode(withProtocolOptions(validConfig(), "{}"));
    config.getVariants().get(0).setProtocolOptionsJson("{\"secret-marker\":1,\"secret-marker\":2}");

    IllegalArgumentException error =
        assertThrows(IllegalArgumentException.class, () -> parse(config));
    assertTrue(
        error.getMessage().contains("config.variants[0].protocolOptionsJson"), error.getMessage());
    assertFalse(error.getMessage().contains("secret-marker"));
    assertEquals(null, error.getCause());
  }

  /** 本地 JSON 约定把 Long 序列化为字符串；协议文本在 HTTP 和 config 中均作为字符串传输，运行时才严格解码为数值。 */
  @Test
  void keepsLargeIntegerProtocolOptionsNumericUnderLocalLongToStringConvention() throws Exception {
    ObjectMapper conventionMapper = longToStringMapper();
    assertEquals(
        "{\"revision\":\"1758880000000\"}",
        conventionMapper.writeValueAsString(Map.of("revision", 1758880000000L)));

    ModelRuntimeConfigParser conventionParser = new ModelRuntimeConfigParser(conventionMapper);
    String options =
        "{\"large\":9007199254740993,\"beyond\":9223372036854775808,"
            + "\"nested\":{\"ratio\":0.12345678901234567890123456789,\"exp\":1.234567890123456789e+45}}";
    String config = withProtocolOptions(validConfig(), options);

    ModelConfigDTO decoded = conventionParser.decode(config);
    assertEquals(options, decoded.getVariants().get(0).getProtocolOptionsJson());
    String encoded = conventionParser.encode(decoded);
    assertTrue(
        encoded.contains("\"protocolOptionsJson\":\"{\\\"large\\\":9007199254740993"), encoded);
    assertEquals(
        options, conventionParser.decode(encoded).getVariants().get(0).getProtocolOptionsJson());
    String httpResponse = conventionMapper.writeValueAsString(decoded);
    assertEquals(
        options,
        conventionMapper
            .readValue(httpResponse, ModelConfigDTO.class)
            .getVariants()
            .get(0)
            .getProtocolOptionsJson());
    String runtime =
        conventionParser.parse(encoded).variants().get(0).protocolOptions().canonicalJson();
    assertTrue(runtime.contains("9007199254740993"), runtime);
    assertTrue(runtime.contains("9223372036854775808"), runtime);
    assertTrue(runtime.contains("0.12345678901234567890123456789"), runtime);
    assertTrue(runtime.contains("1.234567890123456789E+45"), runtime);
    // 协议编码器实际使用的树仍是 JSON 数字；写成 wire 后不能变为字符串或 JS 浮点近似值。
    var wireOptions =
        conventionParser.parse(encoded).variants().get(0).protocolOptions().copyOptions();
    assertEquals(new BigInteger("9007199254740993"), wireOptions.path("large").bigIntegerValue());
    assertEquals(
        new BigInteger("9223372036854775808"), wireOptions.path("beyond").bigIntegerValue());
    assertEquals(
        new BigDecimal("0.12345678901234567890123456789"),
        wireOptions.path("nested").path("ratio").decimalValue());
    String wireJson = JsonMapper.builder().build().writeValueAsString(wireOptions);
    assertTrue(wireJson.contains("\"large\":9007199254740993"), wireJson);
    assertTrue(wireJson.contains("\"beyond\":9223372036854775808"), wireJson);
    assertTrue(wireJson.contains("\"ratio\":0.12345678901234567890123456789"), wireJson);
    assertTrue(wireJson.contains("\"exp\":1.234567890123456789E+45"), wireJson);
  }

  /** 禁用的 reasoning 在描述符上以 falsy 的 tools/reasoning 布尔形式呈现。 */
  @Test
  void exposesReasoningAndToolsAsBooleans() {
    String config =
        validConfig()
            .replace("\"reasoning\":true", "\"reasoning\":false")
            .replace(",\"reasoningEffort\":\"high\"", "");
    var parsed = parse(config);
    assertFalse(parsed.reasoning());
    assertTrue(parsed.tools());
  }

  /** reasoning=false 但 variant 仍携带 reasoningEffort 是自相矛盾配置，必须拒绝。 */
  @Test
  void rejectsReasoningEffortWhenReasoningAbilityIsDisabled() {
    assertInvalid(
        validConfig().replace("\"reasoning\":true", "\"reasoning\":false"),
        "reasoningEffort must be null when config.abilities.reasoning is false");
    assertInvalid(
        validConfig()
            .replace("\"reasoning\":true", "\"reasoning\":false")
            .replace("\"reasoningEffort\":\"high\"", "\"reasoningEffort\":\"off\""),
        "reasoningEffort must be null when config.abilities.reasoning is false");
  }

  /** reasoning=false 且全部 variant 的 reasoningEffort 为 null（协议默认）是合法配置。 */
  @Test
  void acceptsNullReasoningEffortWhenReasoningAbilityIsDisabled() {
    String config =
        validConfig()
            .replace("\"reasoning\":true", "\"reasoning\":false")
            .replace(",\"reasoningEffort\":\"high\"", "");
    var parsed = parse(config);
    assertFalse(parsed.reasoning());
    assertEquals(
        new ModelVariant("quality", null, PromptCacheRetention.SHORT, null),
        parsed.variants().get(0));
  }

  /** 可选 limit.input：合法值可 round-trip，非正数与超过 context 必须拒绝；缺省保持缺省。 */
  @Test
  void parsesOptionalInputLimitAndRejectsInvalidBounds() {
    // input 大于 context 的原始 JSON：candidate 导入常见形态，必须拒绝而不是静默收敛。
    assertInvalid(
        validConfig()
            .replace(
                "\"limit\":{\"context\":128000,\"output\":8192}",
                "\"limit\":{\"context\":128000,\"input\":128001,\"output\":8192}"),
        "config.limit.input must not exceed limit.context");
    assertInvalid(
        validConfig()
            .replace(
                "\"limit\":{\"context\":128000,\"output\":8192}",
                "\"limit\":{\"context\":128000,\"input\":0,\"output\":8192}"),
        "config.limit.input must be a positive integer");

    ModelConfigDTO valid =
        parser.decode(
            validConfig()
                .replace(
                    "\"limit\":{\"context\":128000,\"output\":8192}",
                    "\"limit\":{\"context\":128000,\"input\":100000,\"output\":8192}"));
    assertEquals(100000, valid.getLimit().getInput());
    String encoded = parser.encode(valid);
    assertTrue(encoded.contains("\"input\":100000"), encoded);
    assertEquals(100000, parser.decode(encoded).getLimit().getInput());

    // 缺省与显式 null 等价：decode 后都不参与 runtime，且 encode -> decode 保持等价。
    // （canonical 编码是否写出 null 由注入 mapper 的 inclusion 决定，不属于 parser 契约。）
    assertNull(parser.decode(validConfig()).getLimit().getInput());
    ModelConfigDTO nullInput =
        parser.decode(
            validConfig()
                .replace(
                    "\"limit\":{\"context\":128000,\"output\":8192}",
                    "\"limit\":{\"context\":128000,\"input\":null,\"output\":8192}"));
    assertNull(nullInput.getLimit().getInput());
    assertNull(parser.decode(parser.encode(nullInput)).getLimit().getInput());

    // input 与 output 一样拒绝字符串与小数形态。
    assertInvalid(
        validConfig()
            .replace(
                "\"limit\":{\"context\":128000,\"output\":8192}",
                "\"limit\":{\"context\":128000,\"input\":\"100000\",\"output\":8192}"),
        "limit.input");
    assertInvalid(
        validConfig()
            .replace(
                "\"limit\":{\"context\":128000,\"output\":8192}",
                "\"limit\":{\"context\":128000,\"input\":100000.5,\"output\":8192}"),
        "limit.input");
  }

  /** 缺失字段、错误的 JSON 类型、未知枚举与无效 variant 都明确失败。 */
  @Test
  void rejectsIncompleteOrMistypedExecutableConfiguration() {
    assertInvalid("{}", "config.limit is required");
    assertInvalid(validConfig().replace("128000", "\"128000\""), "limit.context");
    assertInvalid(
        validConfig().replace("[\"TEXT\",\"IMAGE\"]", "[]"), "inputModalities must not be empty");
    assertInvalid(
        validConfig().replace("\"reasoningEffort\":\"high\"", "\"reasoningEffort\":\"   \""),
        "reasoningEffort must not be blank");
    assertInvalid(
        validConfig().replace("\"reasoning\":\"3.6\"", "\"reasoning\":\"-1\""),
        "reasoning must not be negative");
    assertInvalid(
        validConfig().replace("[\"TEXT\",\"IMAGE\"]", "[\"UNKNOWN\"]"), "inputModalities[0]");
  }

  /** 留存必须显式给定已知枚举，输入不能使用数字或带空格的近似值。 */
  @Test
  void requiresExactPromptCacheRetention() {
    assertInvalid(
        validConfig().replace(",\"promptCacheRetention\":\"SHORT\"", ""), "promptCacheRetention");
    for (String token : List.of("null", "1", "\"UNKNOWN\"", "\" SHORT \"")) {
      assertInvalid(
          validConfig()
              .replace("\"promptCacheRetention\":\"SHORT\"", "\"promptCacheRetention\":" + token),
          "promptCacheRetention");
    }
  }

  /** 结构和数值边界会拒绝任何可能导致模型不可用的形态。 */
  @Test
  void rejectsInvalidVariantPricingAndJsonBoundaries() {
    assertInvalid("", "config must not be blank");
    assertInvalid("not-json", "config must be valid JSON");
    assertInvalid("[]", "config is invalid");
    assertInvalid(
        validConfig().replace("\"output\":8192", "\"output\":128001"),
        "must not exceed limit.context");
    assertInvalid(validConfig().replace(VARIANT_JSON, ""), "config.variants must not be empty");
    assertInvalid(validConfig().replace("\"variants\":[{", "\"variants\":[1,{"), "variants[0]");
    assertInvalid(
        validConfig()
            .replace(
                "\"promptCacheRetention\":\"SHORT\"}]",
                "\"promptCacheRetention\":\"SHORT\"},{\"id\":\"quality\",\"promptCacheRetention\":\"NONE\"}]"),
        "duplicate id");
    assertInvalid(
        validConfig().replace("\"defaultVariant\":\"quality\"", "\"defaultVariant\":\"missing\""),
        "defaultVariant must match");
    assertInvalid(
        validConfig().replace("\"input\":\"1.1\"", "\"input\":\"-1\""),
        "input must not be negative");
    assertInvalid(
        validConfig()
            .replace(
                "\"reasoningEffort\":\"high\"", "\"reasoningEffort\":\"" + "a".repeat(65) + "\""),
        "reasoningEffort must not exceed 64 characters");
  }

  /** 意图：验证 variant 严格拒绝未知字段。 */
  @Test
  void rejectsUnknownVariantField() {
    String config =
        validConfig()
            .replace(
                "\"id\":\"quality\",\"reasoningEffort\":\"high\"",
                "\"id\":\"quality\",\"unknownField\":\"value\",\"reasoningEffort\":\"high\"");
    assertInvalid(config, "config.variants[0].unknownField");
  }

  /** 已持久化的 JSON 永远不能被静默修复：null/空白/畸形结构应大声抛出。 */
  @Test
  void rejectsInvalidPersistedJsonShapes() {
    assertInvalid("", "config must not be blank");
    assertInvalid("   ", "config must not be blank");
    assertInvalid("not-json", "config must be valid JSON");
    assertInvalid("null", "config is required");
    assertInvalid("[1,2,3]", "config is invalid");
    assertInvalid("{\"limit\":{}}", "config.limit.context");
    assertInvalid(
        "{\"limit\":{\"context\":1,\"output\":1},\"abilities\":{\"tools\":true,"
            + "\"reasoning\":true,\"inputModalities\":[\"TEXT\"]},"
            + "\"defaultVariant\":\"x\",\"variants\":[],\"pricing\":{"
            + "\"base\":{\"input\":\"0\",\"output\":\"0\",\"cacheRead\":\"0\","
            + "\"cacheWrite\":\"0\",\"cacheWriteByTtl\":{},\"reasoning\":null},"
            + "\"rules\":[],\"changes\":[]}}",
        "config.variants must not be empty");
  }

  /** 持久化配置解码拒绝未知字段、标量强转与尾随文档。 */
  @Test
  void rejectsUnknownFieldsCoercionAndTrailingJson() {
    assertInvalid(
        validConfig().replace("{\"limit\"", "{\"unknown\":true,\"limit\""), "config.unknown");
    assertInvalid(
        validConfig().replace("\"context\":128000", "\"context\":128000.5"), "limit.context");
    assertInvalid(validConfig() + " {}", "config is invalid");
    assertInvalid(
        validConfig().replace("\"id\":\"quality\"", "\"id\":\" quality \""),
        "surrounding whitespace");
    assertInvalid(
        validConfig().replace("\"id\":\"quality\"", "\"id\":\"" + "q".repeat(65) + "\""),
        "config.variants[0].id must not exceed 64 characters");
  }

  /** 类型化 DTO 形式拒绝损坏的必填子结构；缺失 pricing 保持 null，而不是推断为零。 */
  @Test
  void validatesTypedConfigAndNormalizesMissingPricing() {
    ModelConfigDTO base = parser.decode(validConfig());
    assertNotNull(base);
    ModelConfigDTO missingLimit = copy(base, c -> c.setLimit(null));
    IllegalArgumentException limitError =
        assertThrows(IllegalArgumentException.class, () -> parse(missingLimit));
    assertTrue(
        limitError.getMessage().contains("config.limit is required"), limitError.getMessage());

    ModelConfigDTO missingAbilities = copy(base, c -> c.setAbilities(null));
    IllegalArgumentException abilitiesError =
        assertThrows(IllegalArgumentException.class, () -> parse(missingAbilities));
    assertTrue(
        abilitiesError.getMessage().contains("config.abilities is required"),
        abilitiesError.getMessage());

    ModelConfigDTO missingPricing = copy(base, c -> c.setPricing(null));
    assertNull(parse(missingPricing).pricing());

    ModelConfigDTO negativeInput =
        copy(base, c -> c.getPricing().getBase().setInput(new BigDecimal("-1")));
    IllegalArgumentException multiplierError =
        assertThrows(IllegalArgumentException.class, () -> parse(negativeInput));
    assertTrue(
        multiplierError.getMessage().contains("config.pricing.base.input must not be negative"),
        multiplierError.getMessage());
  }

  /** 缺失 pricing 保持未定价；只有显式零定义才代表零费用。 */
  @Test
  void distinguishesMissingPricingFromExplicitZeroPrice() {
    ModelConfigDTO missing = parser.decode(configWithoutPricing());
    ModelConfigDTO partial = parser.decode(configWithPricing("{\"base\":{}}"));
    ModelConfigDTO explicit = parser.decode(configWithPricing(EXPLICIT_ZERO_PRICING));

    assertNull(missing.getPricing());
    assertNotNull(partial.getPricing());
    assertNotNull(explicit.getPricing());
    assertEquals(explicit.getPricing(), partial.getPricing());

    String encoded = parser.encode(missing);
    assertTrue(encoded.contains("\"pricing\":null"), encoded);

    ModelUsage usage = new ModelUsage(1_000_000, 1_000_000, 0, 0, Map.of(), null, null);
    ModelCost zeroCost =
        new ModelCost(
            "USD",
            BigDecimal.ZERO,
            BigDecimal.ZERO,
            BigDecimal.ZERO,
            BigDecimal.ZERO,
            BigDecimal.ZERO,
            BigDecimal.ZERO);
    assertNull(parse(missing).pricing());
    assertEquals(zeroCost, ModelCost.calculate(parse(explicit).pricing(), usage, null, null));
    assertThrows(
        IllegalArgumentException.class,
        () -> parser.decode(configWithPricing("{\"base\":{\"input\":1.1}}")));
  }

  /** 价格对象与规则对象都拒绝未声明的字段。 */
  @Test
  void rejectsUnknownPricingFields() {
    assertInvalid(
        configWithPricing(
            "{\"base\":{\"input\":\"1\"},\"rules\":[],\"changes\":[],\"unexpected\":true}"),
        "config.pricing.unexpected is invalid");
    assertInvalid(
        configWithPricing(
            "{\"base\":{\"input\":\"1\"},\"rules\":[{\"type\":\"input_token_range\","
                + "\"minInputTokens\":0,\"input\":\"2\",\"unexpected\":true}],\"changes\":[]}"),
        "config.pricing.rules[0].unexpected is invalid");
  }

  /** 价格按不带指数的十进制文本保存；位数上限按这段文本计算，很短的指数写法不能展开成超长文本。 */
  @Test
  void limitsPricesByTheirPlainDecimalDigits() {
    String accepted = "{\"base\":{\"input\":\"%s\"},\"rules\":[],\"changes\":[]}";
    String encoded = parser.encode(parser.decode(configWithPricing(accepted.formatted("1e63"))));
    assertTrue(encoded.contains("\"input\":\"1" + "0".repeat(63) + "\""), encoded);

    for (String price : List.of("1e64", "1e2147483647")) {
      assertInvalid(
          configWithPricing(accepted.formatted(price)),
          "config.pricing.base.input precision must not exceed 64");
    }
  }

  private String configWithPricing(String pricingJson) {
    String base = configWithoutPricing();
    return base.substring(0, base.length() - 1) + ",\"pricing\":" + pricingJson + "}";
  }

  private String configWithoutPricing() {
    return "{\"limit\":{\"context\":128000,\"output\":8192},"
        + "\"abilities\":{\"tools\":true,\"reasoning\":true,"
        + "\"inputModalities\":[\"TEXT\",\"IMAGE\"]},"
        + "\"defaultVariant\":\"quality\","
        + "\"variants\":[{\"id\":\"quality\",\"reasoningEffort\":\"high\",\"promptCacheRetention\":\"SHORT\"}]}";
  }

  private static ModelConfigDTO copy(ModelConfigDTO source, Consumer<ModelConfigDTO> mutator) {
    try {
      String json = JsonMapper.builder().build().writeValueAsString(source);
      ModelConfigDTO clone = JsonMapper.builder().build().readValue(json, ModelConfigDTO.class);
      mutator.accept(clone);
      return clone;
    } catch (Exception error) {
      throw new IllegalStateException(error);
    }
  }

  private void assertInvalid(String config, String message) {
    IllegalArgumentException error =
        assertThrows(IllegalArgumentException.class, () -> parse(config));
    assertTrue(error.getMessage().contains(message), error.getMessage());
  }

  /** canonical variant wire：只含 id 与 reasoningEffort。 */
  private static final String VARIANT_JSON =
      "\"variants\":[{\"id\":\"quality\",\"reasoningEffort\":\"high\",\"promptCacheRetention\":\"SHORT\"}],";

  private static final String EXPLICIT_ZERO_PRICING =
      "{\"base\":{\"input\":\"0\",\"output\":\"0\",\"cacheRead\":\"0\",\"cacheWrite\":\"0\","
          + "\"cacheWriteByTtl\":{},\"reasoning\":null},\"rules\":[],\"changes\":[]}";

  /** 厂商原生协议选项 fixture：覆盖嵌套 object、数组、布尔、小数与超出 Integer 范围的整数。 */
  private static final String PROTOCOL_OPTIONS_JSON =
      "{\"metadata\":{\"user_id\":\"u-1\"},\"thinking\":{\"type\":\"enabled\",\"budget_tokens\":4096},"
          + "\"ratio\":0.5,\"revision\":1758880000000,\"flags\":[true,false]}";

  private static String withProtocolOptions(String config, String protocolOptionsJson) {
    return withProtocolOptionsToken(
        config, JsonMapper.builder().build().writeValueAsString(protocolOptionsJson));
  }

  private static String withProtocolOptionsToken(String config, String token) {
    return config.replace(
        "\"reasoningEffort\":\"high\"",
        "\"reasoningEffort\":\"high\",\"protocolOptionsJson\":" + token);
  }

  /** 模拟 HTTP mapper 将 Long 序列化为字符串以避免 JS 精度丢失的契约。 */
  private static ObjectMapper longToStringMapper() {
    SimpleModule module = new SimpleModule();
    module.addSerializer(
        Long.class,
        new ValueSerializer<Long>() {
          @Override
          public void serialize(
              Long value, JsonGenerator generator, SerializationContext serializers) {
            generator.writeString(String.valueOf(value));
          }
        });
    return JsonMapper.builder().addModule(module).build();
  }

  private String validConfig() {
    return "{\"limit\":{\"context\":128000,\"output\":8192},"
        + "\"abilities\":{\"tools\":true,\"reasoning\":true,"
        + "\"inputModalities\":[\"TEXT\",\"IMAGE\"]},"
        + "\"defaultVariant\":\"quality\","
        + VARIANT_JSON
        + "\"pricing\":{\"base\":{\"input\":\"1.1\",\"output\":\"2.2\","
        + "\"cacheRead\":\"0.3\",\"cacheWrite\":\"0.4\","
        + "\"cacheWriteByTtl\":{\"300\":\"0.5\"},\"reasoning\":\"3.6\"},"
        + "\"rules\":[],\"changes\":[]}}";
  }
}
