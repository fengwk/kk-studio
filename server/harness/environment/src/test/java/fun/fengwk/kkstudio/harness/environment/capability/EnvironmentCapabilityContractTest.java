package fun.fengwk.kkstudio.harness.environment.capability;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.common.result.ResultContent;
import fun.fengwk.kkstudio.common.result.TextResultContent;
import fun.fengwk.kkstudio.common.schema.InputSchema;
import fun.fengwk.kkstudio.common.schema.IntegerSchema;
import fun.fengwk.kkstudio.common.schema.StringSchema;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Environment Capability descriptor、参数、请求、结果与规范校验契约测试。 */
class EnvironmentCapabilityContractTest {

  private static final InputSchema SCHEMA =
      new InputSchema(
          null,
          Map.of("path", new StringSchema(null), "offset", new IntegerSchema(null)),
          Set.of("path"),
          false);

  private static final EnvironmentCapabilityDescriptor DESCRIPTOR =
      new EnvironmentCapabilityDescriptor(
          new EnvironmentCapabilityId("fs.read"), SCHEMA, Duration.ofSeconds(10));

  /** defaultTimeout 允许 zero 但不能为负。 */
  @Test
  void validatesDescriptorBounds() {
    assertEquals(
        Duration.ZERO,
        new EnvironmentCapabilityDescriptor(
                new EnvironmentCapabilityId("fs.read"), SCHEMA, Duration.ZERO)
            .defaultTimeout());
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new EnvironmentCapabilityDescriptor(
                new EnvironmentCapabilityId("fs.read"), SCHEMA, Duration.ofSeconds(-1)));
  }

  /** 容错只在 Server 工具入口执行；能力边界不重复数字或 null 归一化。 */
  @Test
  void requiresAlreadyCanonicalCapabilityArguments() {
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new EnvironmentCapabilityCall(
                    "call-1", "{\"offset\":\"10\",\"path\":\"/srv/README.md\"}")
                .validateFor(DESCRIPTOR));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new EnvironmentCapabilityCall("call-1", "{\"offset\":null,\"path\":\"/srv/README.md\"}")
                .validateFor(DESCRIPTOR));
    EnvironmentCapabilityCall call =
        new EnvironmentCapabilityCall("call-1", "{\"offset\":10,\"path\":\"/srv/README.md\"}");
    assertSame(call, call.validateFor(DESCRIPTOR));
  }

  /** 调用 id 必须非空，参数必须是 JSON object，且 schema 错误不能被归一化吞掉。 */
  @Test
  void rejectsInvalidCapabilityCalls() {
    assertThrows(IllegalArgumentException.class, () -> new EnvironmentCapabilityCall(" ", "{}"));
    assertThrows(
        IllegalArgumentException.class, () -> new EnvironmentCapabilityCall("call-1", "[]"));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new EnvironmentCapabilityCall("call-1", "{\"offset\":\"bad\"}")
                .validateFor(DESCRIPTOR));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new EnvironmentCapabilityCall("call-1", "{\"extra\":true,\"path\":\"/srv/a\"}")
                .validateFor(DESCRIPTOR));
  }

  /** 请求构造时完成参数校验，并原样保留调用方给出的 timeout（0 表示无 deadline），不做任何回落。 */
  @Test
  void requestNormalizesCallAndKeepsGivenTimeout() {
    EnvironmentCapabilityExecutionRequest request =
        new EnvironmentCapabilityExecutionRequest(
            DESCRIPTOR,
            new EnvironmentCapabilityCall("call-1", "{\"offset\":20,\"path\":\"/srv/README.md\"}"),
            Duration.ZERO);

    assertEquals("{\"offset\":20,\"path\":\"/srv/README.md\"}", request.call().argumentsJson());
    assertEquals(Duration.ZERO, request.timeout());
  }

  /** timeout 不能为负。 */
  @Test
  void rejectsNegativeRequestTimeout() {
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new EnvironmentCapabilityExecutionRequest(
                DESCRIPTOR,
                new EnvironmentCapabilityCall("call-1", "{\"path\":\"/srv/a\"}"),
                Duration.ofSeconds(-1)));
  }

  /** 图片档位可伴随任意 capability，但只接受运行时支持的三个档位。 */
  @Test
  void validatesImageInputTierValuesForEveryCapability() {
    EnvironmentCapabilityDescriptor read =
        EnvironmentCapabilityCatalog.require(EnvironmentCapabilityIds.FS_READ);
    for (String tier : List.of("720P", "1080P", "ORIGINAL")) {
      EnvironmentCapabilityExecutionRequest request =
          new EnvironmentCapabilityExecutionRequest(
              read,
              new EnvironmentCapabilityCall("read-call", "{\"path\":\"/srv/a.png\"}"),
              Duration.ZERO,
              null,
              null,
              tier);
      assertEquals(tier, request.imageInputTier());
    }
    EnvironmentCapabilityExecutionRequest writeRequest =
        new EnvironmentCapabilityExecutionRequest(
            EnvironmentCapabilityCatalog.require(EnvironmentCapabilityIds.FS_WRITE),
            new EnvironmentCapabilityCall(
                "write-call", "{\"path\":\"/srv/a.png\",\"content\":\"x\"}"),
            Duration.ZERO,
            null,
            null,
            "720P");
    assertEquals("720P", writeRequest.imageInputTier());
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new EnvironmentCapabilityExecutionRequest(
                EnvironmentCapabilityCatalog.require(EnvironmentCapabilityIds.FS_GREP),
                new EnvironmentCapabilityCall("grep-call", "{\"pattern\":\"x\",\"path\":\"/srv\"}"),
                Duration.ZERO,
                null,
                null,
                "480P"));
  }

  /** 新文件的 fs.write 前置条件不带 SHA；edit 仍必须引用现有文件的内容哈希。 */
  @Test
  void expectedFileAllowsMissingShaOnlyForWrite() {
    EnvironmentCapabilityDescriptor write =
        EnvironmentCapabilityCatalog.require(EnvironmentCapabilityIds.FS_WRITE);
    EnvironmentCapabilityDescriptor edit =
        EnvironmentCapabilityCatalog.require(EnvironmentCapabilityIds.FS_EDIT);
    ExpectedFile newFile = new ExpectedFile("/srv/new.txt", null);

    EnvironmentCapabilityExecutionRequest request =
        new EnvironmentCapabilityExecutionRequest(
            write,
            new EnvironmentCapabilityCall(
                "write-call", "{\"path\":\"/srv/new.txt\",\"content\":\"x\"}"),
            Duration.ZERO,
            newFile,
            null,
            null);

    assertEquals(newFile, request.expectedFile());
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new EnvironmentCapabilityExecutionRequest(
                edit,
                new EnvironmentCapabilityCall(
                    "edit-call",
                    "{\"path\":\"/srv/a.txt\",\"edits\":[{\"old_string\":\"a\",\"new_string\":\"b\"}]}"),
                Duration.ZERO,
                newFile,
                null,
                null));
  }

  /** Capability result 的 details JSON 默认值、object 校验和 content 数量边界。 */
  @Test
  void enforcesCapabilityResultBoundaries() {
    assertEquals(64, EnvironmentCapabilityResult.MAX_CONTENT_ITEMS);
    assertEquals(1024 * 1024, EnvironmentCapabilityResult.MAX_DETAILS_JSON_UTF8_BYTES);
    assertEquals(
        "{}", new EnvironmentCapabilityResult("call-1", List.of(), false, " ").detailsJson());
    assertThrows(
        IllegalArgumentException.class,
        () -> new EnvironmentCapabilityResult("call-1", List.of(), false, "[]"));

    List<ResultContent> atLimit = new ArrayList<>();
    for (int index = 0; index < EnvironmentCapabilityResult.MAX_CONTENT_ITEMS; index++) {
      atLimit.add(new TextResultContent("x"));
    }
    assertEquals(
        EnvironmentCapabilityResult.MAX_CONTENT_ITEMS,
        new EnvironmentCapabilityResult("call-1", atLimit, false, "{}").contents().size());

    List<ResultContent> overLimit = new ArrayList<>(atLimit);
    overLimit.add(new TextResultContent("x"));
    assertThrows(
        IllegalArgumentException.class,
        () -> new EnvironmentCapabilityResult("call-1", overLimit, false, "{}"));
    assertThrows(
        IllegalArgumentException.class,
        () -> new EnvironmentCapabilityResult(" ", List.of(), false, "{}"));
    assertThrows(
        NullPointerException.class,
        () -> new EnvironmentCapabilityResult("call-1", null, false, "{}"));
  }

  /** details JSON 的原始 UTF-8 上限校验。 */
  @Test
  void enforcesCapabilityResultDetailsByteLimit() {
    String atLimit =
        "{\"d\":\""
            + "a".repeat(EnvironmentCapabilityResult.MAX_DETAILS_JSON_UTF8_BYTES - 8)
            + "\"}";
    assertEquals(
        atLimit,
        new EnvironmentCapabilityResult("call-1", List.of(), false, atLimit).detailsJson());

    String overLimit =
        "{\"d\":\""
            + "a".repeat(EnvironmentCapabilityResult.MAX_DETAILS_JSON_UTF8_BYTES - 7)
            + "\"}";
    assertThrows(
        IllegalArgumentException.class,
        () -> new EnvironmentCapabilityResult("call-1", List.of(), false, overLimit));
  }
}
