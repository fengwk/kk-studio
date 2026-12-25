package fun.fengwk.kkstudio.platform.configsync;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.model.ModelInputModality;
import fun.fengwk.kkstudio.platform.catalog.dto.ModelConfigDTO;
import fun.fengwk.kkstudio.platform.settings.dto.SystemSettingsToolDTO;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 测试意图：锁定配置同步 YAML 边界的关键不变量——纯标量往返不产生 Java tag、高精度数值保持 BigDecimal、数值/布尔/字符串不互相宽松转换、重复 键与非法
 * tag/别名/非有限浮点被拒绝、未声明字段按 introspection 检出且 Map 动态键不被误删。
 */
class ConfigSyncYamlTest {

  private final ConfigSyncYaml yaml = new ConfigSyncYaml();

  @Test
  void dumpAndParsePreservesScalarTypesWithoutJavaTags() {
    Map<String, Object> document = new LinkedHashMap<>();
    document.put("count", 1800000L);
    document.put("ratio", new BigDecimal("1.25"));
    document.put("enabled", true);
    document.put("protocolOptionsJson", "{\"temperature\":0.5}");
    document.put("nested", Map.of("list", List.of("a", "b")));

    String dumped = yaml.dump(document);

    assertFalse(dumped.contains("!!"), () -> "yaml must not contain java tags: " + dumped);
    Map<String, Object> parsed = yaml.parse(dumped);
    assertInstanceOf(Number.class, parsed.get("count"));
    assertEquals(1800000L, ((Number) parsed.get("count")).longValue());
    assertEquals(
        0, new BigDecimal(parsed.get("ratio").toString()).compareTo(new BigDecimal("1.25")));
    assertEquals(Boolean.TRUE, parsed.get("enabled"));
    assertEquals("{\"temperature\":0.5}", parsed.get("protocolOptionsJson"));
  }

  @Test
  void highPrecisionDecimalRoundTripsWithoutDoubleLoss() {
    BigDecimal precise = new BigDecimal("0.123456789012345678901234567890");
    Map<String, Object> document = new LinkedHashMap<>();
    document.put("ratio", precise);

    Map<String, Object> parsed = yaml.parse(yaml.dump(document));

    Object ratio = parsed.get("ratio");
    assertInstanceOf(BigDecimal.class, ratio);
    assertEquals(0, ((BigDecimal) ratio).compareTo(precise));
    assertEquals(precise.toString(), ratio.toString());
  }

  @Test
  void dtoMapAndYamlConversionsPreserveExactDecimalsAndScale() {
    // 转换链必须保留小数有效位、极值和尾零，而不只是 YAML 标量直接往返。
    for (String text : List.of("0.123456789012345678901234567890", "1e309", "1e-324", "1.5000")) {
      BigDecimal expected = new BigDecimal(text);
      Sample dto = new Sample();
      dto.ratio = expected;

      Map<String, Object> document = yaml.toMap(dto, "sample");
      assertInstanceOf(BigDecimal.class, document.get("ratio"));
      assertEquals(expected, document.get("ratio"));
      assertEquals(expected, yaml.convert(document, Sample.class, "sample").ratio);

      Map<String, Object> parsed = yaml.parse(yaml.dump(document));
      assertInstanceOf(BigDecimal.class, parsed.get("ratio"));
      assertEquals(expected, parsed.get("ratio"));
      assertEquals(expected, yaml.convert(parsed, Sample.class, "sample").ratio);
    }
  }

  @Test
  void rejectsNulInYamlValuesAndKeysWithFieldPath() {
    DomainException value =
        assertThrows(
            DomainException.class,
            () ->
                yaml.parse(
                    "format: kk-studio-user-config-v1\nproviders:\n  - name: \"bad\\0value\"\n"));
    assertTrue(value.getMessage().contains("providers[0].name must not contain NUL"));

    DomainException nestedKey =
        assertThrows(
            DomainException.class, () -> yaml.parse("providers:\n  - \"bad\\0key\": value\n"));
    assertTrue(nestedKey.getMessage().contains("providers[0].bad\u0000key must not contain NUL"));

    DomainException topLevelKey =
        assertThrows(DomainException.class, () -> yaml.parse("\"bad\\0key\": value\n"));
    assertTrue(topLevelKey.getMessage().contains("bad\u0000key must not contain NUL"));
  }

  @Test
  void duplicateKeysAreRejected() {
    assertThrows(DomainException.class, () -> yaml.parse("providers: []\nproviders: []\n"));
  }

  @Test
  void javaSpecificTagIsRejected() {
    assertThrows(
        DomainException.class,
        () -> yaml.parse("value: !!" + Date.class.getName() + " '2020-01-01'\n"));
  }

  @Test
  void nonObjectRootAndNonStringKeysAreRejected() {
    assertThrows(DomainException.class, () -> yaml.parse("- a\n- b\n"));
    assertThrows(DomainException.class, () -> yaml.parse("1: a\n"));
  }

  @Test
  void collectionAliasIsRejected() {
    // 集合别名可构造递归结构导致 StackOverflow，必须在解析期安全拒绝。
    assertThrows(DomainException.class, () -> yaml.parse("providers: &x []\nmodels: *x\n"));
  }

  @Test
  void recursiveAliasIsRejected() {
    assertThrows(DomainException.class, () -> yaml.parse("root: &x\n  self: *x\n"));
  }

  @Test
  void nonFiniteFloatIsRejected() {
    assertThrows(DomainException.class, () -> yaml.parse("ratio: .inf\n"));
    assertThrows(DomainException.class, () -> yaml.parse("ratio: .nan\n"));
  }

  @Test
  void oversizedInputIsRejectedBeforeParsing() {
    String huge = "providers: " + "[x]".repeat(8 * 1024 * 1024);
    assertThrows(DomainException.class, () -> yaml.parse(huge));
  }

  @Test
  void stringIsNotCoercedToNumber() {
    Map<String, Object> node = Map.of("count", "5");
    assertThrows(DomainException.class, () -> yaml.convert(node, Sample.class, "sample"));
  }

  @Test
  void decimalStringIsNotCoercedToDecimal() {
    Map<String, Object> node = Map.of("ratio", "1.5");
    assertThrows(DomainException.class, () -> yaml.convert(node, Sample.class, "sample"));
  }

  @Test
  void numberIsNotCoercedToString() {
    Map<String, Object> node = Map.of("name", 7);
    assertThrows(DomainException.class, () -> yaml.convert(node, Sample.class, "sample"));
  }

  @Test
  void stringIsNotCoercedToBoolean() {
    Map<String, Object> node = Map.of("enabled", "true");
    assertThrows(DomainException.class, () -> yaml.convert(node, Sample.class, "sample"));
  }

  @Test
  void blankStringsAreNotCoercedToNullableScalars() {
    // 空字符串和空白字符串仍是字符串，不能静默变成数字/布尔字段的 null。
    for (String field : List.of("count", "ratio", "enabled")) {
      for (String value : List.of("", " ")) {
        assertThrows(
            DomainException.class,
            () -> yaml.convert(Map.of(field, value), Sample.class, "sample"),
            field);
      }
    }
  }

  @Test
  void enumOrdinalIsRejected() {
    Map<String, Object> node = Map.of("modality", 0);
    assertThrows(DomainException.class, () -> yaml.convert(node, Sample.class, "sample"));
  }

  @Test
  void nestedConversionKeepsProtocolOptionsJsonAsString() {
    Map<String, Object> config = new LinkedHashMap<>();
    config.put("limit", Map.of("context", 1000, "output", 100));
    config.put(
        "abilities", Map.of("tools", true, "reasoning", false, "inputModalities", List.of("TEXT")));
    config.put("defaultVariant", "default");
    config.put(
        "variants",
        List.of(
            Map.of(
                "id", "default",
                "promptCacheRetention", "NONE",
                "protocolOptionsJson", "{\"a\":1}")));
    Map<String, Object> pricing = new LinkedHashMap<>();
    pricing.put(
        "base",
        Map.of(
            "input", "0",
            "output", "0",
            "cacheRead", "0",
            "cacheWrite", "0",
            "cacheWriteByTtl", Map.of(),
            "reasoning", "0"));
    pricing.put("rules", List.of());
    pricing.put("changes", List.of());
    config.put("pricing", pricing);

    ModelConfigDTO dto = yaml.convert(config, ModelConfigDTO.class, "model.config");
    assertEquals("{\"a\":1}", dto.getVariants().get(0).getProtocolOptionsJson());
    assertEquals(Integer.valueOf(1000), dto.getLimit().getContext());
  }

  @Test
  void removeUnknownPropertiesDetectsNestedUnknownModelField() {
    Map<String, Object> config = new LinkedHashMap<>();
    config.put("limit", Map.of("context", 1000, "output", 100, "bogus", 1));
    List<String> removed = new ArrayList<>();

    Object cleaned =
        yaml.removeUnknownProperties(ModelConfigDTO.class, config, "model.config", removed);

    assertEquals(List.of("model.config.limit.bogus"), removed);
    assertTrue(cleaned instanceof Map<?, ?>);
  }

  @Test
  void removeUnknownPropertiesKeepsDynamicMapKeysAndPrunesOnlyUnknownLeaves() {
    Map<String, Object> tool = new LinkedHashMap<>();
    tool.put("modelGatewayBusyRetryMillis", 5000L);
    tool.put("bogus", 1);
    tool.put(
        "permission",
        Map.of("bash", List.of(Map.of("pattern", "*", "action", "allow", "extra", 1))));
    List<String> removed = new ArrayList<>();

    Object cleaned =
        yaml.removeUnknownProperties(SystemSettingsToolDTO.class, tool, "settings.tool", removed);

    assertEquals(List.of("settings.tool.bogus", "settings.tool.permission.bash[0].extra"), removed);
    @SuppressWarnings("unchecked")
    Map<String, Object> result = (Map<String, Object>) cleaned;
    assertEquals(5000L, result.get("modelGatewayBusyRetryMillis"));
    assertNotNull(result.get("permission"));
    assertFalse(result.containsKey("bogus"));
  }

  /** 意图：空白输入与 null 节点是边界错误，不能进入解析或强类型转换路径。 */
  @Test
  void blankYamlAndNullConversionAreRejected() {
    assertThrows(DomainException.class, () -> yaml.parse(null));
    assertThrows(DomainException.class, () -> yaml.parse("   "));
    assertThrows(DomainException.class, () -> yaml.convert(null, Sample.class, "sample"));
  }

  /** 意图：嵌套 map 的非字符串键在解析期即被拒绝，不能进入强类型转换。 */
  @Test
  void nestedNonStringKeyIsRejected() {
    assertThrows(DomainException.class, () -> yaml.parse("providers:\n  - 1: a\n"));
  }

  /** 意图：六十进制浮点虽被 SnakeYAML 识别为 float，但 BigDecimal 无法表达，必须作为非法 YAML 拒绝而非静默失真。 */
  @Test
  void sexagesimalFloatIsRejected() {
    assertThrows(DomainException.class, () -> yaml.parse("ratio: 1:20:30.5\n"));
  }

  /** 严格类型测试用的最小 DTO：公开字段足以让 Jackson introspection 识别。 */
  public static class Sample {

    public Long count;
    public BigDecimal ratio;
    public String name;
    public Boolean enabled;
    public ModelInputModality modality;
  }
}
