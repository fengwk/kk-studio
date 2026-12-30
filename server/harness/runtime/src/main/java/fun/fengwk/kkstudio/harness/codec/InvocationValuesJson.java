package fun.fengwk.kkstudio.harness.codec;

import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.ValueDeserializer;
import tools.jackson.databind.annotation.JsonDeserialize;
import tools.jackson.databind.annotation.JsonSerialize;
import tools.jackson.databind.ser.std.ToStringSerializer;

import fun.fengwk.kkstudio.common.json.StrictJson;
import fun.fengwk.kkstudio.common.number.DecimalLongs;
import fun.fengwk.kkstudio.harness.api.entry.ModelSelection;
import fun.fengwk.kkstudio.harness.api.tool.ToolInputReceipt;

import java.time.Instant;
import java.util.UUID;

/** 历史 Entry 和调用行共用的值绑定。仅实体编号使用十进制字符串，序号和耗时仍为数字。 */
public final class InvocationValuesJson {
  private InvocationValuesJson() {}

  public static final StrictJson JSON =
      StrictJson.create(
          builder ->
              builder
                  .addMixIn(ToolInputReceipt.class, Receipt.class)
                  .addMixIn(ModelSelection.class, Selection.class));

  private record Receipt(
      UUID submissionId,
      @JsonSerialize(using = ToStringSerializer.class) @JsonDeserialize(using = PositiveId.class)
          Long actorId,
      Instant acceptedAt) {}

  private record Selection(
      @JsonSerialize(using = ToStringSerializer.class) @JsonDeserialize(using = PositiveId.class)
          Long modelRef,
      String variant) {}

  public static final class PositiveId extends ValueDeserializer<Long> {
    @Override
    public Long deserialize(JsonParser parser, DeserializationContext context) {
      if (!parser.hasToken(JsonToken.VALUE_STRING)) {
        return (Long) context.handleUnexpectedToken(Long.class, parser);
      }
      return DecimalLongs.parsePositive(parser.getString(), "id");
    }
  }
}
