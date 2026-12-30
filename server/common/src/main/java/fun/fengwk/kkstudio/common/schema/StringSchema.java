package fun.fengwk.kkstudio.common.schema;

import java.util.regex.Pattern;

/** 字符串 schema。 */
public record StringSchema(String description, Integer minLength, String pattern)
    implements SchemaElement {

  public StringSchema(String description) {
    this(description, null, null);
  }

  public StringSchema(String description, Integer minLength) {
    this(description, minLength, null);
  }

  public StringSchema {
    if (minLength != null && minLength < 0) {
      throw new IllegalArgumentException("minLength must be non-negative");
    }
    if (pattern != null) {
      Pattern.compile(pattern);
    }
  }
}
