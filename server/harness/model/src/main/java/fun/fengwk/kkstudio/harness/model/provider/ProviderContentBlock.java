package fun.fengwk.kkstudio.harness.model.provider;

/** Provider 无关的消息内容单元。 */
public sealed interface ProviderContentBlock
    permits ProviderTextBlock,
        ProviderImageBlock,
        ProviderDocumentBlock,
        ProviderAudioBlock,
        ProviderVideoBlock,
        ProviderThinkingBlock,
        ProviderRedactedThinkingBlock,
        ProviderOpaqueBlock,
        ProviderJsonBlock,
        ProviderToolCallBlock,
        ProviderToolResultBlock,
        ProviderResourceBlock,
        ProviderSystemToolAdditionBlock,
        ProviderSystemHostedToolAdditionBlock,
        ProviderSystemToolRemovalBlock {

  /** 原生回放数据；没有原生数据的块返回 null，携带 {@code providerBlockData} 组件的记录自动覆盖。 */
  default ProviderBlockData providerBlockData() {
    return null;
  }
}
