package fun.fengwk.kkstudio.common.schema;

import java.util.Objects;

/** 数组 schema。 */
public record ArraySchema(String description, SchemaElement items, Integer maxItems)
    implements SchemaElement {

  public ArraySchema(String description, SchemaElement items) {
    this(description, items, null);
  }

  public ArraySchema {
    items = Objects.requireNonNull(items, "items");
    if (maxItems != null && maxItems < 0) {
      throw new IllegalArgumentException("maxItems must be non-negative");
    }
  }
}
