package fun.fengwk.kkstudio.harness.model;

import java.util.Objects;
import java.util.Set;

/**
 * 当前 turn 所选 Model 的运行时描述。
 *
 * <p>{@code providerName} 是 {@link FrozenModelIdentity} 编码的供应商身份（{@code
 * ownerUUID:providerUUID}）；{@code modelName} 是 {@link FrozenModelIdentity} 编码的模型或模型组身份；{@code
 * modelId} 是发往上游 Provider 的 wire 模型标识。能力以非空 {@code inputModalities} 集合与 {@code tools} / {@code
 * reasoning}、中途 system 消息及消息级 effort 四个 primitive 布尔直接表达。 本 turn 选中的有效 variant 与输出预算存放在 ephemeral
 * 执行值与 durable invocation request 中，与该 descriptor 并列。
 *
 * <p>Provider 类型与 prompt-cache 留存档位冻结在 {@code ModelRequestSpec} 与所选 variant 中，不在本 descriptor
 * 重复；成本（pricing）不属于执行期描述，读取投影按记录的模型选择与当前 catalog 价格计算。
 */
public record ModelDescriptor(
    String providerName,
    String modelName,
    String modelId,
    Set<ModelInputModality> inputModalities,
    boolean tools,
    boolean reasoning,
    boolean midConversationSystemMessages,
    boolean messageLevelEffort) {

  public ModelDescriptor {
    providerName = requireName(providerName, "providerName");
    modelName = requireName(modelName, "modelName");
    modelId = requireName(modelId, "modelId");
    inputModalities = requireInputModalities(inputModalities);
  }

  private static Set<ModelInputModality> requireInputModalities(
      Set<ModelInputModality> inputModalities) {
    Objects.requireNonNull(inputModalities, "inputModalities");
    if (inputModalities.isEmpty()) {
      throw new IllegalArgumentException("inputModalities must not be empty");
    }
    return Set.copyOf(inputModalities);
  }

  private static String requireName(String value, String name) {
    if (value == null || value.isBlank()) {
      throw new IllegalArgumentException(name + " must not be blank");
    }
    if (!value.equals(value.strip())) {
      throw new IllegalArgumentException(name + " must not contain surrounding whitespace");
    }
    if (name.equals("providerName") && value.indexOf('/') >= 0) {
      throw new IllegalArgumentException(name + " must not contain '/'");
    }
    return value;
  }
}
