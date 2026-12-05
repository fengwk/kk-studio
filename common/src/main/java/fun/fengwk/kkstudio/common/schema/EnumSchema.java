package fun.fengwk.kkstudio.common.schema;

import java.util.List;

/** 字符串枚举 schema。 */
public record EnumSchema(String description, List<String> values, Integer minLength)
    implements SchemaElement {

  public EnumSchema(String description, List<String> values) {
    this(description, values, null);
  }

  public EnumSchema {
    values = List.copyOf(values);
    if (values.isEmpty() || values.stream().anyMatch(value -> value == null || value.isBlank())) {
      throw new IllegalArgumentException("values must contain non-blank entries");
    }
    if (minLength != null && minLength < 0) {
      throw new IllegalArgumentException("minLength must be non-negative");
    }
  }
}
