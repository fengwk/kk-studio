package fun.fengwk.kkstudio.common.schema;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;

/** {@link InputValidator} 对各种 SchemaElement（字符串、整数、数值、布尔、枚举、数组、对象）的递归匹配与非法输入拦截测试。 */
class InputValidatorTest {
  @Test
  void validatesStrictRootObject() {
    InputSchema schema =
        new InputSchema("args", Map.of("count", new IntegerSchema("count")), Set.of(), false);
    InputValidator.validate(" ", schema);
    InputValidator.validate(null, schema);
    assertThrows(
        IllegalArgumentException.class,
        () -> InputValidator.validate("{\"count\":1,\"count\":2}", schema));
    assertThrows(IllegalArgumentException.class, () -> InputValidator.validate("{} {}", schema));
    assertEquals(
        "argumentsJson must be a JSON object",
        assertThrows(IllegalArgumentException.class, () -> InputValidator.validate("[]", schema))
            .getMessage());
  }

  /** 验证基本标量字段类型不匹配时均被明确拒绝。 */
  @Test
  void rejectsScalarTypeMismatches() {
    InputSchema schema =
        new InputSchema(
            "scalars",
            Map.of(
                "str", new StringSchema("s"),
                "num", new NumberSchema("n"),
                "bool", new BooleanSchema("b")),
            Set.of(),
            false);

    assertThrows(
        IllegalArgumentException.class, () -> InputValidator.validate("{\"str\":123}", schema));
    assertThrows(
        IllegalArgumentException.class, () -> InputValidator.validate("{\"num\":\"abc\"}", schema));
    assertThrows(
        IllegalArgumentException.class,
        () -> InputValidator.validate("{\"bool\":\"true\"}", schema));

    assertDoesNotThrow(
        () -> InputValidator.validate("{\"str\":\"ok\",\"num\":3.14,\"bool\":true}", schema));
  }

  /** Bounded strings count Unicode code points and bounded arrays reject excess elements. */
  @Test
  void validatesStringAndArrayBounds() {
    InputSchema schema =
        new InputSchema(
            "bounded",
            Map.of(
                "name", new StringSchema("name", 2),
                "tags", new ArraySchema("tags", new StringSchema("tag", 1), 2),
                "state", new EnumSchema("state", List.of("ready", "ok"), 5)),
            Set.of("name", "tags", "state"),
            false);

    assertDoesNotThrow(
        () ->
            InputValidator.validate(
                "{\"name\":\"😀x\",\"tags\":[\"x\"],\"state\":\"ready\"}", schema));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            InputValidator.validate(
                "{\"name\":\"😀\",\"tags\":[\"x\"],\"state\":\"ready\"}", schema));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            InputValidator.validate(
                "{\"name\":\"ok\",\"tags\":[\"\"],\"state\":\"ready\"}", schema));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            InputValidator.validate(
                "{\"name\":\"ok\",\"tags\":[\"a\",\"b\",\"c\"],\"state\":\"ready\"}", schema));
    assertThrows(
        IllegalArgumentException.class,
        () -> InputValidator.validate("{\"name\":\"ok\",\"tags\":[],\"state\":\"ok\"}", schema));
  }

  /** Strings and arrays without declared bounds accept any length. */
  @Test
  void acceptsAnyLengthWithoutBounds() {
    InputSchema schema =
        new InputSchema(
            "unbounded",
            Map.of(
                "text", new StringSchema("text"),
                "items", new ArraySchema("items", new StringSchema(null))),
            Set.of("text", "items"),
            false);

    assertDoesNotThrow(
        () -> InputValidator.validate("{\"text\":\"\",\"items\":[\"\",\"x\",\"more\"]}", schema));
  }

  /** 验证 integer 字段只接受整型，拒绝浮点数与非数字。 */
  @Test
  void validatesIntegerField() {
    InputSchema schema =
        new InputSchema("int", Map.of("count", new IntegerSchema("c")), Set.of("count"), false);

    assertDoesNotThrow(() -> InputValidator.validate("{\"count\":10}", schema));
    assertThrows(
        IllegalArgumentException.class, () -> InputValidator.validate("{\"count\":10.5}", schema));
    assertThrows(
        IllegalArgumentException.class,
        () -> InputValidator.validate("{\"count\":\"10\"}", schema));
  }

  /** 验证枚举字段必须为 string 且值必须在 enum values 内。 */
  @Test
  void validatesEnumValues() {
    InputSchema schema =
        new InputSchema(
            "enum",
            Map.of("choice", new EnumSchema("c", List.of("A", "B"))),
            Set.of("choice"),
            false);

    assertDoesNotThrow(() -> InputValidator.validate("{\"choice\":\"A\"}", schema));
    assertDoesNotThrow(() -> InputValidator.validate("{\"choice\":\"B\"}", schema));

    IllegalArgumentException error =
        assertThrows(
            IllegalArgumentException.class,
            () -> InputValidator.validate("{\"choice\":\"C\"}", schema));
    assertTrue(error.getMessage().contains("must be one of [A, B]"));

    assertThrows(
        IllegalArgumentException.class, () -> InputValidator.validate("{\"choice\":1}", schema));
  }

  /** 验证数组与嵌套对象的递归校验，以及必填项与未知字段约束。 */
  @Test
  void validatesRecursiveArraysAndObjects() {
    InputSchema schema =
        new InputSchema(
            "nested",
            Map.of(
                "items",
                new ArraySchema(
                    "arr",
                    new ObjectSchema(
                        "obj",
                        Map.of(
                            "id", new IntegerSchema("id"),
                            "name", new StringSchema("name")),
                        Set.of("id"),
                        false))),
            Set.of("items"),
            false);

    assertEquals(
        "argumentsJson does not match inputSchema: $.items[1] must be object",
        assertThrows(
                IllegalArgumentException.class,
                () -> InputValidator.validate("{\"items\":[{\"id\":1},false]}", schema))
            .getMessage());
    assertEquals(
        "argumentsJson does not match inputSchema: $.items is required",
        assertThrows(IllegalArgumentException.class, () -> InputValidator.validate(" ", schema))
            .getMessage());

    // 合法嵌套
    assertDoesNotThrow(
        () ->
            InputValidator.validate(
                "{\"items\":[{\"id\":1,\"name\":\"alpha\"},{\"id\":2}]}", schema));

    // 缺少数组元素的必填属性 id
    assertThrows(
        IllegalArgumentException.class,
        () -> InputValidator.validate("{\"items\":[{\"name\":\"alpha\"}]}", schema));

    // 数组元素含有未声明的额外字段（additionalProperties=false）
    assertThrows(
        IllegalArgumentException.class,
        () -> InputValidator.validate("{\"items\":[{\"id\":1,\"extra\":true}]}", schema));

    // items 本身不是数组
    assertThrows(
        IllegalArgumentException.class,
        () -> InputValidator.validate("{\"items\":{\"id\":1}}", schema));

    // 顶层缺少必填项 items
    assertThrows(IllegalArgumentException.class, () -> InputValidator.validate("{}", schema));
  }
}
