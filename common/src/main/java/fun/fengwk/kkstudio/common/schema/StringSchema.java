package fun.fengwk.kkstudio.common.schema;

/** 字符串 schema。 */
public record StringSchema(String description, Integer minLength) implements SchemaElement {

  public StringSchema(String description) {
    this(description, null);
  }

  public StringSchema {
    if (minLength != null && minLength < 0) {
      throw new IllegalArgumentException("minLength must be non-negative");
    }
  }
}
