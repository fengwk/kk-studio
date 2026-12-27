package fun.fengwk.kkstudio.harness.api.tool;

import org.jspecify.annotations.Nullable;
import tools.jackson.databind.JsonNode;

/** 从归一化的 read 参数提取窗口；缺省值由读取端填充。 */
public record ReadWindowArguments(
    @Nullable Integer offset, @Nullable Integer limit, @Nullable Integer columnOffset) {

  public static final int MAX_LIMIT = 2000;

  public static ReadWindowArguments parse(JsonNode arguments) {
    if (arguments == null || !arguments.isObject()) {
      throw new IllegalArgumentException("read arguments must be an object");
    }
    return new ReadWindowArguments(
        positiveInt(arguments, "offset", Integer.MAX_VALUE),
        positiveInt(arguments, "limit", MAX_LIMIT),
        positiveInt(arguments, "column_offset", Integer.MAX_VALUE));
  }

  private static @Nullable Integer positiveInt(JsonNode arguments, String field, int max) {
    JsonNode value = arguments.get(field);
    if (value == null || value.isNull()) {
      return null;
    }
    if (!value.isIntegralNumber()
        || !value.canConvertToInt()
        || value.intValue() < 1
        || value.intValue() > max) {
      throw new IllegalArgumentException(
          field + " must be a positive integer no greater than " + max);
    }
    return value.intValue();
  }
}
