package fun.fengwk.kkstudio.platform.harness.model;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.github.benmanes.caffeine.cache.Ticker;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import tools.jackson.databind.json.JsonMapper;

import fun.fengwk.kkstudio.harness.model.ImageInputTier;
import fun.fengwk.kkstudio.harness.model.ModelInputModality;
import fun.fengwk.kkstudio.harness.model.provider.ProviderAudioBlock;
import fun.fengwk.kkstudio.harness.model.provider.ProviderBlockData;
import fun.fengwk.kkstudio.harness.model.provider.ProviderContentBlock;
import fun.fengwk.kkstudio.harness.model.provider.ProviderDocumentBlock;
import fun.fengwk.kkstudio.harness.model.provider.ProviderImageBlock;
import fun.fengwk.kkstudio.harness.model.provider.ProviderMediaCapabilities;
import fun.fengwk.kkstudio.harness.model.provider.ProviderMessage;
import fun.fengwk.kkstudio.harness.model.provider.ProviderMessageRole;
import fun.fengwk.kkstudio.harness.model.provider.ProviderReplayAffinity;
import fun.fengwk.kkstudio.harness.model.provider.ProviderReplayFormat;
import fun.fengwk.kkstudio.harness.model.provider.ProviderResourceBlock;
import fun.fengwk.kkstudio.harness.model.provider.ProviderTextBlock;
import fun.fengwk.kkstudio.harness.model.provider.ProviderThinkingBlock;
import fun.fengwk.kkstudio.harness.model.provider.ProviderToolResultBlock;
import fun.fengwk.kkstudio.harness.model.provider.ProviderType;
import fun.fengwk.kkstudio.harness.model.provider.ProviderVideoBlock;
import fun.fengwk.kkstudio.platform.plugin.resource.SessionResourceUri;
import fun.fengwk.kkstudio.platform.storage.service.StorageBlobContentService;
import fun.fengwk.kkstudio.platform.storage.service.StorageBlobManager;
import fun.fengwk.kkstudio.platform.storage.service.StorageFileGrants;
import fun.fengwk.kkstudio.platform.storage.service.model.StorageBlob;
import fun.fengwk.kkstudio.platform.storage.service.model.StorageBlobContent;

import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Provider attempt 的 Resource 物化契约：只有用户普通内容与 TOOL 结果内容中的、model 与协议同时支持的媒体才内联为
 * Base64；其余一律确定性文本回退，且任何路径都不产生 URL、不读取未授权内容。
 *
 * <p>测试意图涵盖：四类媒体块与模态/能力交集、DOCUMENT 仅 PDF、SYSTEM/ASSISTANT 与非支持媒体类型的免读取回退、缺失或转 DELETING 的 Blob
 * 每次都重新判定状态（含缓存命中）、声明大小与单次 request 字符总量上限（重复与嵌套引用同样计入）、缓存对读 取的合并，以及 assistant block
 * metadata、顺序和嵌套元数据的透传。
 *
 * <p>图片档位部分额外覆盖：档位决定实际送达的像素尺寸（含档位缺失时的平台默认）、档位框内逐字节直通、request 字符预算按转化后的实际字符数记账， 以及档位转化失败时整个 attempt
 * 显式失败而不是退回原图。
 */
class ProviderResourceMaterializerTest {
  private static final ProviderMediaCapabilities NO_MEDIA =
      new ProviderMediaCapabilities(Set.of(), Set.of());

  private static final UUID FILE_TOKEN = new UUID(1, 1);
  private static final UUID OTHER_FILE_TOKEN = new UUID(1, 2);

  private static StorageFileGrants fileGrants() {
    var grants = mock(StorageFileGrants.class);
    when(grants.resolve(FILE_TOKEN)).thenReturn(Optional.of(BLOB_ID));
    when(grants.resolve(OTHER_FILE_TOKEN)).thenReturn(Optional.of(OTHER_BLOB_ID));
    return grants;
  }

  private static final Long BLOB_ID = 1L;
  private static final Long OTHER_BLOB_ID = 2L;
  private static final byte[] BYTES = new byte[] {0, 1, 2};
  private static final String IMAGE_DATA_URI = "data:image/png;base64,AAEC";
  // 原字节档位：内联/预算/缓存用例只验证字节直通语义，不引入解码（扫描件语义的固定夹具）。
  private static final ProviderResourceBlock IMAGE_RESOURCE =
      new ProviderResourceBlock(
          FILE_TOKEN,
          "scan.png",
          null,
          null,
          "tiny preview",
          ImageInputTier.ORIGINAL,
          null,
          null,
          null,
          null);
  private static final ProviderMediaCapabilities ALL_MEDIA =
      new ProviderMediaCapabilities(
          Set.of(
              ModelInputModality.IMAGE,
              ModelInputModality.AUDIO,
              ModelInputModality.VIDEO,
              ModelInputModality.DOCUMENT),
          Set.of(
              ModelInputModality.IMAGE,
              ModelInputModality.AUDIO,
              ModelInputModality.VIDEO,
              ModelInputModality.DOCUMENT));

  // ---------- 支持媒体的内联路径 ----------

  @Test
  void imageResourceWithImageModalityAndCapabilityProducesInlineDataUri() {
    StorageBlobManager blobManager = mock(StorageBlobManager.class);
    StorageBlobContentService contentService = mock(StorageBlobContentService.class);
    when(blobManager.getBlob(BLOB_ID)).thenReturn(activeBlob("image/png", BYTES.length));
    stubContent(contentService, BLOB_ID, "image/png", BYTES);

    List<ProviderMessage> materialized =
        materializer(blobManager, contentService)
            .materialize(
                List.of(new ProviderMessage(ProviderMessageRole.USER, List.of(IMAGE_RESOURCE))),
                Set.of(ModelInputModality.IMAGE),
                ALL_MEDIA);

    ProviderImageBlock image =
        assertInstanceOf(ProviderImageBlock.class, materialized.get(0).contents().get(1));
    assertEquals("image/png", image.mediaType());
    assertEquals(IMAGE_DATA_URI, image.source());
    ProviderTextBlock imageLabel =
        assertInstanceOf(ProviderTextBlock.class, materialized.get(0).contents().get(0));
    assertTrue(imageLabel.text().contains("resource://files/" + FILE_TOKEN));
    assertTrue(imageLabel.text().contains("Original size: 1 x 1"));
    assertTrue(imageLabel.text().contains("Display size: 1 x 1"));
    assertFalse(imageLabel.text().contains("Multiply coordinates"));
    verify(contentService)
        .readBlobContent(eq(BLOB_ID), eq(defaultReaderLimits().maxBlobBytes()), any());
    // 内联路径绝不触碰预签名能力。
    verify(blobManager, never()).presignOriginalUrl(any());
    verify(blobManager, never()).presignPreviewUrl(any());
  }

  @Test
  void audioAndVideoProduceBase64DataUrisInsteadOfUrls() {
    StorageBlobManager blobManager = mock(StorageBlobManager.class);
    StorageBlobContentService contentService = mock(StorageBlobContentService.class);
    when(blobManager.getBlob(BLOB_ID)).thenReturn(activeBlob("audio/mpeg", BYTES.length));
    stubContent(contentService, BLOB_ID, "audio/mpeg", BYTES);
    ProviderResourceMaterializer materializer = materializer(blobManager, contentService);

    ProviderAudioBlock audio =
        assertInstanceOf(
            ProviderAudioBlock.class,
            materializer
                .materialize(
                    List.of(new ProviderMessage(ProviderMessageRole.USER, List.of(IMAGE_RESOURCE))),
                    Set.of(ModelInputModality.AUDIO),
                    ALL_MEDIA)
                .get(0)
                .contents()
                .get(0));

    StorageBlobManager videoBlobManager = mock(StorageBlobManager.class);
    StorageBlobContentService videoContentService = mock(StorageBlobContentService.class);
    when(videoBlobManager.getBlob(BLOB_ID)).thenReturn(activeBlob("video/mp4", BYTES.length));
    stubContent(videoContentService, BLOB_ID, "video/mp4", BYTES);
    ProviderVideoBlock video =
        assertInstanceOf(
            ProviderVideoBlock.class,
            materializer(videoBlobManager, videoContentService)
                .materialize(
                    List.of(new ProviderMessage(ProviderMessageRole.USER, List.of(IMAGE_RESOURCE))),
                    Set.of(ModelInputModality.VIDEO),
                    ALL_MEDIA)
                .get(0)
                .contents()
                .get(0));

    assertTrue(audio.source().startsWith("data:audio/mpeg;base64,"), audio.source());
    assertEquals(
        "data:audio/mpeg;base64," + Base64.getEncoder().encodeToString(BYTES), audio.source());
    assertEquals(
        "data:video/mp4;base64," + Base64.getEncoder().encodeToString(BYTES), video.source());
  }

  @Test
  void pdfResourceProducesDocumentBlockOnlyForApplicationPdf() {
    StorageBlobManager blobManager = mock(StorageBlobManager.class);
    StorageBlobContentService contentService = mock(StorageBlobContentService.class);
    when(blobManager.getBlob(BLOB_ID)).thenReturn(activeBlob("application/pdf", BYTES.length));
    stubContent(contentService, BLOB_ID, "application/pdf", BYTES);

    ProviderDocumentBlock document =
        assertInstanceOf(
            ProviderDocumentBlock.class,
            materializer(blobManager, contentService)
                .materialize(
                    List.of(new ProviderMessage(ProviderMessageRole.USER, List.of(IMAGE_RESOURCE))),
                    Set.of(ModelInputModality.DOCUMENT),
                    ALL_MEDIA)
                .get(0)
                .contents()
                .get(0));

    assertEquals("application/pdf", document.mediaType());
    assertEquals("data:application/pdf;base64,AAEC", document.source());
  }

  @Test
  void nonPdfDocumentNeverFabricatesDocumentBlock() {
    StorageBlobManager blobManager = mock(StorageBlobManager.class);
    StorageBlobContentService contentService = mock(StorageBlobContentService.class);
    when(blobManager.getBlob(BLOB_ID)).thenReturn(activeBlob("application/msword", BYTES.length));

    List<ProviderMessage> materialized =
        materializer(blobManager, contentService)
            .materialize(
                List.of(new ProviderMessage(ProviderMessageRole.USER, List.of(IMAGE_RESOURCE))),
                Set.of(ModelInputModality.DOCUMENT),
                ALL_MEDIA);

    ProviderTextBlock fallback =
        assertInstanceOf(ProviderTextBlock.class, materialized.get(0).contents().get(0));
    assertTrue(fallback.text().contains("mediaType: application/msword"), fallback.text());
    verify(contentService, never()).readBlobContent(any(), anyLong(), any());
  }

  /** 意图：工具结果媒体优先走原生 TOOL 位置；只有 USER 位置可用时追加一条标注来源的 USER 媒体消息；两侧都不可用则显式失败。 */
  @Test
  void toolResultMediaUsesNativeToolPositionOrSourcedUserMessage() {
    StorageBlobManager blobManager = mock(StorageBlobManager.class);
    StorageBlobContentService contentService = mock(StorageBlobContentService.class);
    when(blobManager.getBlob(BLOB_ID)).thenReturn(activeBlob("image/png", BYTES.length));
    stubContent(contentService, BLOB_ID, "image/png", BYTES);
    ProviderResourceBlock scaledToolImage =
        new ProviderResourceBlock(
            FILE_TOKEN, "scan.png", null, null, "tiny preview", null, 4000, 2000, 1280, 640);
    ProviderToolResultBlock toolResult =
        new ProviderToolResultBlock(
            "call-image", "read", List.of(scaledToolImage), false, "{\"bytes\":3}");
    ProviderMediaCapabilities userOnly =
        new ProviderMediaCapabilities(Set.of(ModelInputModality.IMAGE), Set.of());
    ProviderMediaCapabilities toolOnly =
        new ProviderMediaCapabilities(Set.of(), Set.of(ModelInputModality.IMAGE));

    // 能力只声明在用户位置：TOOL 结果保留确定性文本事实，随后追加一条标注来源 callId/blobId 的 USER 媒体消息。
    List<ProviderMessage> deferred =
        materializer(blobManager, contentService)
            .materialize(
                List.of(new ProviderMessage(ProviderMessageRole.TOOL, List.of(toolResult))),
                Set.of(ModelInputModality.IMAGE),
                userOnly);
    assertEquals(2, deferred.size());
    ProviderToolResultBlock kept =
        assertInstanceOf(ProviderToolResultBlock.class, deferred.get(0).contents().get(0));
    ProviderTextBlock deferredText =
        assertInstanceOf(ProviderTextBlock.class, kept.contents().get(0));
    assertTrue(deferredText.text().contains("separate user message"), deferredText.text());
    ProviderMessage userMedia = deferred.get(1);
    assertEquals(ProviderMessageRole.USER, userMedia.role());
    ProviderTextBlock source =
        assertInstanceOf(ProviderTextBlock.class, userMedia.contents().get(0));
    assertTrue(source.text().contains("call-image"), source.text());
    assertTrue(source.text().contains(FILE_TOKEN.toString()), source.text());
    ProviderTextBlock imageLabel =
        assertInstanceOf(ProviderTextBlock.class, userMedia.contents().get(1));
    assertTrue(imageLabel.text().startsWith("Tool call call-image image: resource://files/"));
    assertTrue(imageLabel.text().contains("Original size: 4000 x 2000"));
    assertTrue(imageLabel.text().contains("Display size: 1280 x 640"));
    assertTrue(imageLabel.text().contains("Multiply coordinates … to map to the original image."));
    ProviderImageBlock image =
        assertInstanceOf(ProviderImageBlock.class, userMedia.contents().get(2));
    assertEquals(IMAGE_DATA_URI, image.source());
    verify(contentService, times(1))
        .readBlobContent(eq(BLOB_ID), eq(defaultReaderLimits().maxBlobBytes()), any());

    // 能力只声明在工具结果位置：TOOL 内容正常内联，用户普通内容显式失败。
    ProviderToolResultBlock inlined =
        assertInstanceOf(
            ProviderToolResultBlock.class,
            materializer(blobManager, contentService)
                .materialize(
                    List.of(new ProviderMessage(ProviderMessageRole.TOOL, List.of(toolResult))),
                    Set.of(ModelInputModality.IMAGE),
                    toolOnly)
                .get(0)
                .contents()
                .get(0));
    ProviderTextBlock nativeImageLabel =
        assertInstanceOf(ProviderTextBlock.class, inlined.contents().get(0));
    assertTrue(nativeImageLabel.text().startsWith("Image: resource://files/"));
    ProviderImageBlock nativeImage =
        assertInstanceOf(ProviderImageBlock.class, inlined.contents().get(1));
    assertEquals(IMAGE_DATA_URI, nativeImage.source());
    IllegalArgumentException userError =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                materializer(blobManager, contentService)
                    .materialize(
                        List.of(
                            new ProviderMessage(ProviderMessageRole.USER, List.of(IMAGE_RESOURCE))),
                        Set.of(ModelInputModality.IMAGE),
                        toolOnly));
    assertTrue(userError.getMessage().contains("user messages"), userError.getMessage());
  }

  @Test
  void userImageWithoutCapabilityFailsBeforeReadingContent() {
    StorageBlobManager blobManager = mock(StorageBlobManager.class);
    StorageBlobContentService contentService = mock(StorageBlobContentService.class);
    when(blobManager.getBlob(BLOB_ID)).thenReturn(activeBlob("image/png", BYTES.length));
    IllegalArgumentException error =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                materializer(blobManager, contentService)
                    .materialize(
                        List.of(
                            new ProviderMessage(ProviderMessageRole.USER, List.of(IMAGE_RESOURCE))),
                        Set.of(ModelInputModality.IMAGE),
                        NO_MEDIA));
    assertTrue(error.getMessage().contains("cannot be sent"), error.getMessage());
    verify(contentService, never()).readBlobContent(any(), anyLong(), any());
    verify(blobManager, never()).presignOriginalUrl(any());
  }

  /** 意图：工具结果图片在两个位置都不可用时显式失败，而不是被静默降级成文本描述。 */
  @Test
  void toolResultMediaWithoutAnyLegalPositionFailsExplicitly() {
    StorageBlobManager blobManager = mock(StorageBlobManager.class);
    StorageBlobContentService contentService = mock(StorageBlobContentService.class);
    when(blobManager.getBlob(BLOB_ID)).thenReturn(activeBlob("image/png", BYTES.length));
    ProviderToolResultBlock toolResult =
        new ProviderToolResultBlock("call-image", "read", List.of(IMAGE_RESOURCE), false, "{}");

    IllegalArgumentException error =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                materializer(blobManager, contentService)
                    .materialize(
                        List.of(new ProviderMessage(ProviderMessageRole.TOOL, List.of(toolResult))),
                        Set.of(ModelInputModality.IMAGE),
                        NO_MEDIA));
    assertTrue(
        error.getMessage().contains("neither user messages nor tool results"), error.getMessage());
    verify(contentService, never()).readBlobContent(any(), anyLong(), any());
  }

  /**
   * 意图：非图片媒体（AUDIO / VIDEO / 仅 PDF 的 DOCUMENT）在 TOOL 位置不支持、USER 位置支持时，和图片一样以真实字节投影为带来源的 USER
   * 消息，而不是被静默降级成文本描述。
   */
  @Test
  void toolResultNonImageMediaProjectsToSourcedUserMessage() {
    assertProjectedNonImageUserMedia("audio/wav", ModelInputModality.AUDIO);
    assertProjectedNonImageUserMedia("video/mp4", ModelInputModality.VIDEO);
    assertProjectedNonImageUserMedia("application/pdf", ModelInputModality.DOCUMENT);
  }

  /** 意图：图片没有任何可用位置时显式失败，且失败发生在读取之前。 */
  @Test
  void imageWithoutAnyMediaCapabilityFailsExplicitlyWithoutReading() {
    StorageBlobManager blobManager = mock(StorageBlobManager.class);
    StorageBlobContentService contentService = mock(StorageBlobContentService.class);
    when(blobManager.getBlob(BLOB_ID)).thenReturn(activeBlob("image/png", BYTES.length));

    IllegalArgumentException error =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                materializer(blobManager, contentService)
                    .materialize(
                        List.of(
                            new ProviderMessage(ProviderMessageRole.USER, List.of(IMAGE_RESOURCE))),
                        Set.of(ModelInputModality.IMAGE),
                        NO_MEDIA));

    assertTrue(error.getMessage().contains("scan.png"), error.getMessage());
    assertTrue(error.getMessage().contains("image/png"), error.getMessage());
    assertTrue(error.getMessage().contains("does not accept IMAGE"), error.getMessage());
    verify(contentService, never()).readBlobContent(any(), anyLong(), any());
    verify(blobManager, never()).presignOriginalUrl(any());
  }

  /** 意图：模型没有声明 IMAGE 输入时图片显式失败，而不是被描述成文本。 */
  @Test
  void unsupportedModelModalityFailsExplicitlyForImages() {
    StorageBlobManager blobManager = mock(StorageBlobManager.class);
    StorageBlobContentService contentService = mock(StorageBlobContentService.class);
    when(blobManager.getBlob(BLOB_ID)).thenReturn(activeBlob("image/png", BYTES.length));

    IllegalArgumentException error =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                materializer(blobManager, contentService)
                    .materialize(
                        List.of(
                            new ProviderMessage(ProviderMessageRole.USER, List.of(IMAGE_RESOURCE))),
                        Set.of(ModelInputModality.TEXT),
                        ALL_MEDIA));

    assertTrue(error.getMessage().contains("model does not declare IMAGE"), error.getMessage());
    verify(contentService, never()).readBlobContent(any(), anyLong(), any());
  }

  /** 意图：非图片媒体保持既有文本回退，且回退不读取内容、不产生任何 URL。 */
  @Test
  void nonImageWithoutCapabilityFallsBackToTextWithStorageFacts() {
    StorageBlobManager blobManager = mock(StorageBlobManager.class);
    StorageBlobContentService contentService = mock(StorageBlobContentService.class);
    when(blobManager.getBlob(BLOB_ID)).thenReturn(activeBlob("audio/mpeg", BYTES.length));

    List<ProviderMessage> materialized =
        materializer(blobManager, contentService)
            .materialize(
                List.of(new ProviderMessage(ProviderMessageRole.USER, List.of(IMAGE_RESOURCE))),
                Set.of(ModelInputModality.AUDIO),
                NO_MEDIA);

    ProviderTextBlock fallback =
        assertInstanceOf(ProviderTextBlock.class, materialized.get(0).contents().get(0));
    assertTrue(fallback.text().contains("[Resource: scan.png]"), fallback.text());
    assertTrue(fallback.text().contains("mediaType: audio/mpeg"), fallback.text());
    assertTrue(fallback.text().contains("size: 3"), fallback.text());
    assertTrue(fallback.text().contains("preview: tiny preview"), fallback.text());
    verify(contentService, never()).readBlobContent(any(), anyLong(), any());
    verify(blobManager, never()).presignOriginalUrl(any());

    List<ProviderMessage> unsupportedModality =
        materializer(blobManager, contentService)
            .materialize(
                List.of(new ProviderMessage(ProviderMessageRole.USER, List.of(IMAGE_RESOURCE))),
                Set.of(ModelInputModality.TEXT),
                ALL_MEDIA);
    ProviderTextBlock text =
        assertInstanceOf(ProviderTextBlock.class, unsupportedModality.get(0).contents().get(0));
    assertTrue(text.text().contains("uri: " + SessionResourceUri.format(FILE_TOKEN)), text.text());
    verify(contentService, never()).readBlobContent(any(), anyLong(), any());
  }

  // ---------- 角色边界 ----------

  /** 意图：媒体内联只允许 USER 与 native TOOL 结果两个位置；其他角色（如 ASSISTANT）的 Resource 一律文本回退， 绝不读取内容或产生预签名 URL。 */
  @ParameterizedTest
  @EnumSource(
      value = ProviderMessageRole.class,
      names = {"ASSISTANT"})
  void assistantResourcesAlwaysFallBackToText(ProviderMessageRole role) {
    StorageBlobManager blobManager = mock(StorageBlobManager.class);
    StorageBlobContentService contentService = mock(StorageBlobContentService.class);
    when(blobManager.getBlob(BLOB_ID)).thenReturn(activeBlob("image/png", BYTES.length));

    List<ProviderMessage> materialized =
        materializer(blobManager, contentService)
            .materialize(
                List.of(new ProviderMessage(role, List.of(IMAGE_RESOURCE), "max")),
                Set.of(ModelInputModality.IMAGE),
                ALL_MEDIA);

    ProviderTextBlock fallback =
        assertInstanceOf(ProviderTextBlock.class, materialized.get(0).contents().get(0));
    assertTrue(fallback.text().contains("[Resource: scan.png]"), fallback.text());
    assertEquals("max", materialized.get(0).reasoningEffort());
    verify(contentService, never()).readBlobContent(any(), anyLong(), any());
    verify(blobManager, never()).presignOriginalUrl(any());
  }

  /** 意图：消息契约在进入物化器之前就拒绝错位的工具内容。 */
  @Test
  void malformedMediaPositionsAreRejectedByMessageContract() {
    ProviderToolResultBlock nested =
        new ProviderToolResultBlock("call", "read", List.of(IMAGE_RESOURCE), false, "{}");
    assertThrows(
        IllegalArgumentException.class,
        () -> new ProviderMessage(ProviderMessageRole.TOOL, List.of(IMAGE_RESOURCE)));
    assertThrows(
        IllegalArgumentException.class,
        () -> new ProviderMessage(ProviderMessageRole.USER, List.of(nested)));
  }

  // ---------- Blob 事实 ----------

  @Test
  void missingOrDeletingBlobFallsBackWithoutMediaFacts() {
    StorageBlobManager blobManager = mock(StorageBlobManager.class);
    StorageBlobContentService contentService = mock(StorageBlobContentService.class);
    when(blobManager.getBlob(BLOB_ID)).thenReturn(null);
    ProviderResourceMaterializer materializer = materializer(blobManager, contentService);

    List<ProviderMessage> missing =
        materializer.materialize(
            List.of(new ProviderMessage(ProviderMessageRole.USER, List.of(IMAGE_RESOURCE))),
            Set.of(ModelInputModality.IMAGE),
            ALL_MEDIA);
    String missingText = ((ProviderTextBlock) missing.get(0).contents().get(0)).text();
    assertTrue(missingText.contains("[Resource: scan.png]"), missingText);
    assertFalse(missingText.contains("mediaType:"), missingText);
    assertTrue(missingText.contains("preview: tiny preview"), missingText);

    StorageBlob deleting = activeBlob("image/png", BYTES.length);
    deleting.setRefCount(0);
    when(blobManager.getBlob(BLOB_ID)).thenReturn(deleting);
    List<ProviderMessage> deletingMessages =
        materializer.materialize(
            List.of(new ProviderMessage(ProviderMessageRole.USER, List.of(IMAGE_RESOURCE))),
            Set.of(ModelInputModality.IMAGE),
            ALL_MEDIA);
    String deletingText = ((ProviderTextBlock) deletingMessages.get(0).contents().get(0)).text();
    assertFalse(deletingText.contains("mediaType:"), deletingText);
    verify(contentService, never()).readBlobContent(any(), anyLong(), any());
    verify(blobManager, never()).presignOriginalUrl(any());
  }

  /** 意图：即使缓存已有同一 Blob 的 data URI，每次都重新判定 ACTIVE；转 DELETING 后必须回退且不再读取。 */
  @Test
  void cacheHitStillRequiresActiveMetadataOnEveryAttempt() {
    StorageBlobManager blobManager = mock(StorageBlobManager.class);
    StorageBlobContentService contentService = mock(StorageBlobContentService.class);
    when(blobManager.getBlob(BLOB_ID)).thenReturn(activeBlob("image/png", BYTES.length));
    stubContent(contentService, BLOB_ID, "image/png", BYTES);
    ProviderResourceMaterializer materializer = materializer(blobManager, contentService);
    ProviderMessage message =
        new ProviderMessage(ProviderMessageRole.USER, List.of(IMAGE_RESOURCE));

    assertInstanceOf(
        ProviderImageBlock.class,
        materializer
            .materialize(List.of(message), Set.of(ModelInputModality.IMAGE), ALL_MEDIA)
            .get(0)
            .contents()
            .get(1));

    StorageBlob deleting = activeBlob("image/png", BYTES.length);
    deleting.setRefCount(0);
    when(blobManager.getBlob(BLOB_ID)).thenReturn(deleting);

    ProviderTextBlock fallback =
        assertInstanceOf(
            ProviderTextBlock.class,
            materializer
                .materialize(List.of(message), Set.of(ModelInputModality.IMAGE), ALL_MEDIA)
                .get(0)
                .contents()
                .get(0));
    assertFalse(fallback.text().contains("mediaType:"), fallback.text());
    // 仅第一次尝试发生读取：缓存命中路径同样受 ACTIVE 前置判定约束。
    verify(contentService, times(1)).readBlobContent(any(), anyLong(), any());
  }

  @Test
  void repeatedResourceOccurrencesAreReadOncePerAttempt() {
    StorageBlobManager blobManager = mock(StorageBlobManager.class);
    StorageBlobContentService contentService = mock(StorageBlobContentService.class);
    when(blobManager.getBlob(BLOB_ID)).thenReturn(activeBlob("image/png", BYTES.length));
    stubContent(contentService, BLOB_ID, "image/png", BYTES);

    List<ProviderMessage> materialized =
        materializer(blobManager, contentService)
            .materialize(
                List.of(
                    new ProviderMessage(ProviderMessageRole.USER, List.of(IMAGE_RESOURCE)),
                    new ProviderMessage(ProviderMessageRole.USER, List.of(IMAGE_RESOURCE))),
                Set.of(ModelInputModality.IMAGE),
                ALL_MEDIA);

    assertEquals(
        IMAGE_DATA_URI, ((ProviderImageBlock) materialized.get(0).contents().get(1)).source());
    assertEquals(
        IMAGE_DATA_URI, ((ProviderImageBlock) materialized.get(1).contents().get(1)).source());
    verify(contentService, times(1))
        .readBlobContent(eq(BLOB_ID), eq(defaultReaderLimits().maxBlobBytes()), any());
  }

  // ---------- 图片输入档位 ----------

  /** 意图：档位是请求事实，同一 Blob 的两个档位必须各自成条目、各自产出自己的像素尺寸。 */
  @Test
  void imageTierDeterminesDeliveredPixelsAndIsolatesCacheEntries() {
    byte[] png = TestImages.png(4000, 2000);
    StorageBlobManager blobManager = mock(StorageBlobManager.class);
    StorageBlobContentService contentService = mock(StorageBlobContentService.class);
    when(blobManager.getBlob(BLOB_ID)).thenReturn(activeBlob("image/png", png.length));
    stubContent(contentService, BLOB_ID, "image/png", png);
    ProviderResourceMaterializer materializer = materializer(blobManager, contentService);

    assertEquals(1280, materializedImageWidth(materializer, tieredResource(ImageInputTier.P720)));
    assertEquals(1920, materializedImageWidth(materializer, tieredResource(ImageInputTier.P1080)));
    ProviderTextBlock label =
        assertInstanceOf(
            ProviderTextBlock.class,
            materializer
                .materialize(
                    List.of(
                        new ProviderMessage(
                            ProviderMessageRole.USER,
                            List.of(tieredResource(ImageInputTier.P720)))),
                    Set.of(ModelInputModality.IMAGE),
                    ALL_MEDIA)
                .get(0)
                .contents()
                .get(0));
    assertTrue(label.text().startsWith("Image: resource://files/" + FILE_TOKEN));
    assertTrue(label.text().contains("Original size: 4000 x 2000"));
    assertTrue(label.text().contains("Display size: 1280 x 640"));
    assertTrue(label.text().contains("Multiply coordinates … to map to the original image."));
    // 档位是缓存 key 的组成部分：两次读取不会互相复用转化结果。
    verify(contentService, times(2)).readBlobContent(eq(BLOB_ID), anyLong(), any());
  }

  /** 意图：未指定档位的媒体按系统设置的默认档位送达（这里设为 1080P），而不是原图或写死的 720P。 */
  @Test
  void unspecifiedImageTierUsesTheConfiguredDefault() {
    byte[] png = TestImages.png(4000, 2000);
    StorageBlobManager blobManager = mock(StorageBlobManager.class);
    StorageBlobContentService contentService = mock(StorageBlobContentService.class);
    when(blobManager.getBlob(BLOB_ID)).thenReturn(activeBlob("image/png", png.length));
    stubContent(contentService, BLOB_ID, "image/png", png);

    ProviderResourceBlock withoutTier =
        new ProviderResourceBlock(
            FILE_TOKEN, "scan.png", null, null, "tiny preview", null, null, null, null, null);

    ProviderResourceMaterializer materializer =
        new ProviderResourceMaterializer(
            blobManager,
            contentService,
            () -> ImageInputTier.P1080,
            TestImageModelViews.of(contentService),
            fileGrants());

    assertEquals(1920, materializedImageWidth(materializer, withoutTier));
  }

  /** 意图：档位框内的图片逐字节直通（不重编码、不加任何前缀），字节数与原文件一致。 */
  @Test
  void imageWithinTierBoxIsDeliveredAsExactOriginalBytes() {
    byte[] png = TestImages.png(200, 100);
    StorageBlobManager blobManager = mock(StorageBlobManager.class);
    StorageBlobContentService contentService = mock(StorageBlobContentService.class);
    when(blobManager.getBlob(BLOB_ID)).thenReturn(activeBlob("image/png", png.length));
    stubContent(contentService, BLOB_ID, "image/png", png);

    ProviderImageBlock image =
        firstImage(
            materializer(blobManager, contentService),
            tieredResource(ImageInputTier.P720),
            Set.of(ModelInputModality.IMAGE),
            ALL_MEDIA);

    assertEquals(
        "data:image/png;base64," + Base64.getEncoder().encodeToString(png), image.source());
  }

  /** 意图：已有显示尺寸表示上传时已缩放，provider 物化必须将存储字节直接送达，不再按档位缩放。 */
  @Test
  void storedImageDimensionsBypassProviderRescaling() {
    StorageBlobManager blobManager = mock(StorageBlobManager.class);
    StorageBlobContentService contentService = mock(StorageBlobContentService.class);
    when(blobManager.getBlob(BLOB_ID)).thenReturn(activeBlob("image/png", BYTES.length));
    stubContent(contentService, BLOB_ID, "image/png", BYTES);
    ProviderResourceBlock storedImage =
        new ProviderResourceBlock(
            FILE_TOKEN,
            "scan.png",
            null,
            null,
            "preview",
            ImageInputTier.P720,
            4000,
            2000,
            1280,
            640);

    ProviderImageBlock image =
        firstImage(
            materializer(blobManager, contentService),
            storedImage,
            Set.of(ModelInputModality.IMAGE),
            ALL_MEDIA);

    assertEquals(IMAGE_DATA_URI, image.source());
    verify(contentService)
        .readBlobContent(eq(BLOB_ID), eq(defaultReaderLimits().maxBlobBytes()), any());
  }

  /** 意图：持久模型视图的真实尺寸与缩放事实进入图片标签，而非源图片的声明推测。 */
  @Test
  void persistedModelViewDimensionsDriveImageLabel() {
    StorageBlobManager blobManager = mock(StorageBlobManager.class);
    StorageBlobContentService contentService = mock(StorageBlobContentService.class);
    ProviderImageModelViewService modelViewService = mock(ProviderImageModelViewService.class);
    Long viewBlobId = OTHER_BLOB_ID;
    when(blobManager.getBlob(BLOB_ID)).thenReturn(activeBlob("image/png", BYTES.length));
    when(modelViewService.resolveForInline(
            eq(BLOB_ID),
            eq("image/png"),
            eq((long) BYTES.length),
            eq(ImageInputTier.P720),
            any(),
            any()))
        .thenReturn(
            new ProviderImageModelViewService.ResolvedView(
                new ProviderImageModelViewService.ModelView(
                    viewBlobId, "image/png", BYTES.length, 4000, 2000, 1280, 640, true),
                null));
    stubContent(contentService, viewBlobId, "image/png", BYTES);
    ProviderResourceMaterializer materializer =
        new ProviderResourceMaterializer(
            blobManager, contentService, () -> ImageInputTier.P720, modelViewService, fileGrants());

    List<ProviderMessage> messages =
        materializer.materialize(
            List.of(new ProviderMessage(ProviderMessageRole.USER, List.of(tieredResource(null)))),
            Set.of(ModelInputModality.IMAGE),
            ALL_MEDIA);

    ProviderTextBlock label =
        assertInstanceOf(ProviderTextBlock.class, messages.get(0).contents().get(0));
    assertTrue(label.text().contains("Original size: 4000 x 2000"));
    assertTrue(label.text().contains("Display size: 1280 x 640"));
    assertTrue(label.text().contains("Multiply coordinates … to map to the original image."));
    ProviderImageBlock image =
        assertInstanceOf(ProviderImageBlock.class, messages.get(0).contents().get(1));
    assertEquals(IMAGE_DATA_URI, image.source());
    verify(contentService)
        .readBlobContent(eq(viewBlobId), eq(defaultReaderLimits().maxBlobBytes()), any());
  }

  /** 意图：缩放后的实际字符数只有在读取完成后才知道，request 预算必须按实际产物记账，而不是按原始大小。 */
  @Test
  void requestBudgetAccountsActualTransformedCharacters() {
    byte[] png = TestImages.png(4000, 2000);
    StorageBlobManager blobManager = mock(StorageBlobManager.class);
    StorageBlobContentService contentService = mock(StorageBlobContentService.class);
    when(blobManager.getBlob(BLOB_ID)).thenReturn(activeBlob("image/png", png.length));
    stubContent(contentService, BLOB_ID, "image/png", png);
    ProviderResourceBlock resource = tieredResource(ImageInputTier.P720);

    ProviderImageBlock image =
        firstImage(
            materializer(blobManager, contentService),
            resource,
            Set.of(ModelInputModality.IMAGE),
            ALL_MEDIA);
    long actualChars = image.source().length();
    long rawChars = ProviderInlineBlobReader.estimatedDataUriChars("image/png", png.length);
    assertTrue(actualChars < rawChars, "缩小的图片必须比原图更小，否则该用例无法证明按实际产物记账：" + actualChars);

    // 预算等于实际产物字符数：必须成功（若按原始大小记账就会误判为超限）。
    assertEquals(
        actualChars,
        firstImage(
                materializer(blobManager, contentService, defaultReaderLimits(), actualChars),
                resource,
                Set.of(ModelInputModality.IMAGE),
                ALL_MEDIA)
            .source()
            .length());
    // 预算比实际产物少一个字符：整个 attempt 显式失败，绝不丢弃或截断图片。
    IllegalArgumentException error =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                materializer(blobManager, contentService, defaultReaderLimits(), actualChars - 1L)
                    .materialize(
                        List.of(new ProviderMessage(ProviderMessageRole.USER, List.of(resource))),
                        Set.of(ModelInputModality.IMAGE),
                        ALL_MEDIA));
    assertTrue(error.getMessage().contains("characters"), error.getMessage());
  }

  /** 意图：档位框内的图片按原始字节记账（直通不缩小），预算同样以真实送达的字符为准。 */
  @Test
  void imageWithinTierBoxIsAccountedByRawCharacters() {
    byte[] png = TestImages.png(200, 100);
    StorageBlobManager blobManager = mock(StorageBlobManager.class);
    StorageBlobContentService contentService = mock(StorageBlobContentService.class);
    when(blobManager.getBlob(BLOB_ID)).thenReturn(activeBlob("image/png", png.length));
    stubContent(contentService, BLOB_ID, "image/png", png);
    ProviderResourceBlock resource = tieredResource(ImageInputTier.P720);
    long rawChars = ProviderInlineBlobReader.estimatedDataUriChars("image/png", png.length);

    assertEquals(
        rawChars,
        firstImage(
                materializer(blobManager, contentService, defaultReaderLimits(), rawChars),
                resource,
                Set.of(ModelInputModality.IMAGE),
                ALL_MEDIA)
            .source()
            .length());
    assertThrows(
        IllegalArgumentException.class,
        () ->
            materializer(blobManager, contentService, defaultReaderLimits(), rawChars - 1L)
                .materialize(
                    List.of(new ProviderMessage(ProviderMessageRole.USER, List.of(resource))),
                    Set.of(ModelInputModality.IMAGE),
                    ALL_MEDIA));
  }

  /** 意图：TOOL 结果里的图片同样按冻结档位送达（默认 720P 由工具结果物化器写入）。 */
  @Test
  void toolResultImageUsesItsFrozenTier() {
    byte[] png = TestImages.png(4000, 2000);
    StorageBlobManager blobManager = mock(StorageBlobManager.class);
    StorageBlobContentService contentService = mock(StorageBlobContentService.class);
    when(blobManager.getBlob(BLOB_ID)).thenReturn(activeBlob("image/png", png.length));
    stubContent(contentService, BLOB_ID, "image/png", png);

    ProviderToolResultBlock inlined =
        assertInstanceOf(
            ProviderToolResultBlock.class,
            materializer(blobManager, contentService)
                .materialize(
                    List.of(
                        new ProviderMessage(
                            ProviderMessageRole.TOOL,
                            List.of(
                                new ProviderToolResultBlock(
                                    "call-image",
                                    "read",
                                    List.of(tieredResource(ImageInputTier.P720)),
                                    false,
                                    "{}")))),
                    Set.of(ModelInputModality.IMAGE),
                    ALL_MEDIA)
                .get(0)
                .contents()
                .get(0));

    ProviderImageBlock image =
        assertInstanceOf(ProviderImageBlock.class, inlined.contents().get(1));
    assertEquals(
        1280, TestImages.decode(image.mediaType(), decodeSource(image.source())).getWidth());
  }

  /** 意图：档位转化不可完成（动画/多帧）时整个 attempt 显式失败，绝不静默退回原图或首帧。 */
  @Test
  void untransformableImageFailsTheWholeAttemptExplicitly() {
    byte[] animated = TestImages.animatedGif(2000, 1000, 3);
    StorageBlobManager blobManager = mock(StorageBlobManager.class);
    StorageBlobContentService contentService = mock(StorageBlobContentService.class);
    when(blobManager.getBlob(BLOB_ID)).thenReturn(activeBlob("image/gif", animated.length));
    stubContent(contentService, BLOB_ID, "image/gif", animated);

    IllegalArgumentException error =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                materializer(blobManager, contentService)
                    .materialize(
                        List.of(
                            new ProviderMessage(
                                ProviderMessageRole.USER,
                                List.of(
                                    new ProviderResourceBlock(
                                        FILE_TOKEN,
                                        "anim.gif",
                                        null,
                                        null,
                                        "preview",
                                        ImageInputTier.P720,
                                        null,
                                        null,
                                        null,
                                        null)))),
                        Set.of(ModelInputModality.IMAGE),
                        ALL_MEDIA));
    assertTrue(error.getMessage().contains("multi-frame"), error.getMessage());
    assertNoStorageLeakOnFailure(error);
    verify(blobManager, never()).presignOriginalUrl(any());
    verify(blobManager, never()).presignPreviewUrl(any());
  }

  /** 意图：档位转化失败（声明 MIME 与内容不一致、超出解码像素预算）必须整体失败，且失败路径不产生任何 URL 或内容回显。 */
  @Test
  void mismatchedMediaTypeFailsExplicitlyWithoutStorageLeak() {
    byte[] png = TestImages.png(4000, 2000);
    StorageBlobManager blobManager = mock(StorageBlobManager.class);
    StorageBlobContentService contentService = mock(StorageBlobContentService.class);
    when(blobManager.getBlob(BLOB_ID)).thenReturn(activeBlob("image/jpeg", png.length));
    stubContent(contentService, BLOB_ID, "image/jpeg", png);

    IllegalArgumentException error =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                materializer(blobManager, contentService)
                    .materialize(
                        List.of(
                            new ProviderMessage(
                                ProviderMessageRole.USER,
                                List.of(tieredResource(ImageInputTier.P720)))),
                        Set.of(ModelInputModality.IMAGE),
                        ALL_MEDIA));

    assertTrue(error.getMessage().contains("cannot be decoded"), error.getMessage());
    assertNoStorageLeakOnFailure(error);
    verify(blobManager, never()).presignOriginalUrl(any());
    verify(blobManager, never()).presignPreviewUrl(any());
  }

  /** 意图：解码像素预算在读取像素前生效；失败是确定性的，不产生 URL，也不生成部分请求。 */
  @Test
  void oversizedDeclaredPixelsFailBeforeDecodingWithoutStorageLeak() {
    byte[] hugeHeader = TestImages.pngWithDeclaredDimensions(20_000, 20_000);
    StorageBlobManager blobManager = mock(StorageBlobManager.class);
    StorageBlobContentService contentService = mock(StorageBlobContentService.class);
    when(blobManager.getBlob(BLOB_ID)).thenReturn(activeBlob("image/png", hugeHeader.length));
    stubContent(contentService, BLOB_ID, "image/png", hugeHeader);

    IllegalArgumentException error =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                materializer(blobManager, contentService)
                    .materialize(
                        List.of(
                            new ProviderMessage(
                                ProviderMessageRole.USER,
                                List.of(tieredResource(ImageInputTier.P720)))),
                        Set.of(ModelInputModality.IMAGE),
                        ALL_MEDIA));

    assertTrue(error.getMessage().contains("pixel budget"), error.getMessage());
    assertNoStorageLeakOnFailure(error);
    verify(blobManager, never()).presignOriginalUrl(any());
    verify(blobManager, never()).presignPreviewUrl(any());
  }

  /** 失败路径的共同断言：错误信息不回显内容，也不产生任何 URL 形态的文本。 */
  private static void assertNoStorageLeakOnFailure(IllegalArgumentException error) {
    assertFalse(error.getMessage().contains("http"), error.getMessage());
    assertFalse(error.getMessage().contains("base64"), error.getMessage());
    assertFalse(error.getMessage().contains("data:"), error.getMessage());
  }

  private static ProviderResourceBlock tieredResource(ImageInputTier tier) {
    return new ProviderResourceBlock(
        FILE_TOKEN, "scan.png", null, null, "tiny preview", tier, null, null, null, null);
  }

  private static int materializedImageWidth(
      ProviderResourceMaterializer materializer, ProviderResourceBlock resource) {
    ProviderImageBlock image =
        firstImage(materializer, resource, Set.of(ModelInputModality.IMAGE), ALL_MEDIA);
    return TestImages.decode(image.mediaType(), decodeSource(image.source())).getWidth();
  }

  private static ProviderImageBlock firstImage(
      ProviderResourceMaterializer materializer,
      ProviderResourceBlock resource,
      Set<ModelInputModality> inputModalities,
      ProviderMediaCapabilities mediaCapabilities) {
    return assertInstanceOf(
        ProviderImageBlock.class,
        materializer
            .materialize(
                List.of(new ProviderMessage(ProviderMessageRole.USER, List.of(resource))),
                inputModalities,
                mediaCapabilities)
            .get(0)
            .contents()
            .get(1));
  }

  private static byte[] decodeSource(String dataUri) {
    return Base64.getDecoder().decode(dataUri.substring(dataUri.indexOf(";base64,") + 8));
  }

  @Test
  void externalizedTextAlwaysProducesModelNoticeWithoutStorageAccess() {
    StorageBlobManager blobManager = mock(StorageBlobManager.class);
    StorageBlobContentService contentService = mock(StorageBlobContentService.class);
    ProviderResourceBlock externalizedText =
        new ProviderResourceBlock(
            FILE_TOKEN, "demo.txt", 12345L, 100L, "first 20 lines", null, null, null, null, null);

    List<ProviderMessage> result =
        materializer(blobManager, contentService)
            .materialize(
                List.of(new ProviderMessage(ProviderMessageRole.USER, List.of(externalizedText))),
                Set.of(ModelInputModality.IMAGE, ModelInputModality.TEXT),
                ALL_MEDIA);

    ProviderTextBlock text =
        assertInstanceOf(ProviderTextBlock.class, result.get(0).contents().get(0));
    assertTrue(
        text.text()
            .contains(
                "The complete output is available as a session resource:\n"
                    + SessionResourceUri.format(FILE_TOKEN)),
        text.text());
    assertTrue(text.text().contains("Name: demo.txt"), text.text());
    assertTrue(text.text().contains("Size: 12345 bytes, 100 lines"), text.text());
    assertTrue(
        text.text()
            .contains(
                "Use the read tool with this resource URI and offset/limit to page through the"
                    + " complete output."),
        text.text());
    verify(blobManager, never()).getBlob(any());
    verify(contentService, never()).readBlobContent(any(), anyLong(), any());
    verify(blobManager, never()).presignOriginalUrl(any());
  }

  @Test
  void externalizedPreviewKeepsSpecialCharactersAndTrailingWhitespace() {
    // 预览为真实工具输出：模板渲染不能转义或剥离结尾空白。
    ProviderResourceBlock resource =
        new ProviderResourceBlock(
            FILE_TOKEN, "<&>.txt", 12L, 2L, "<&> {{literal}}\n ", null, null, null, null, null);
    ProviderTextBlock text =
        assertInstanceOf(
            ProviderTextBlock.class,
            materializer(mock(StorageBlobManager.class), mock(StorageBlobContentService.class))
                .materialize(
                    List.of(new ProviderMessage(ProviderMessageRole.USER, List.of(resource))),
                    Set.of(ModelInputModality.TEXT),
                    ALL_MEDIA)
                .get(0)
                .contents()
                .get(0));
    assertEquals(
        "[Output externalized. The preview below is incomplete; do not treat it as the full result.\n\n"
            + "The complete output is available as a session resource:\n"
            + SessionResourceUri.format(FILE_TOKEN)
            + "\nName: <&>.txt\nSize: 12 bytes, 2 lines\n"
            + "Use the read tool with this resource URI and offset/limit to page through the complete output.]\n\n"
            + "--- preview ---\n<&> {{literal}}\n ",
        text.text());
  }

  @Test
  void externalizedTextWithoutPreviewEndsAtPreviewMarker() {
    // 空预览不应凭模板尾部换行新增模型可见内容。
    ProviderResourceBlock resource =
        new ProviderResourceBlock(FILE_TOKEN, "x", 0L, 0L, "", null, null, null, null, null);
    ProviderTextBlock text =
        assertInstanceOf(
            ProviderTextBlock.class,
            materializer(mock(StorageBlobManager.class), mock(StorageBlobContentService.class))
                .materialize(
                    List.of(new ProviderMessage(ProviderMessageRole.USER, List.of(resource))),
                    Set.of(ModelInputModality.TEXT),
                    ALL_MEDIA)
                .get(0)
                .contents()
                .get(0));
    assertTrue(text.text().endsWith("\n\n--- preview ---"), text.text());
  }

  // ---------- 大小上限 ----------

  @Test
  void singleFileBeyondReaderLimitFailsExplicitlyBeforeReading() {
    StorageBlobManager blobManager = mock(StorageBlobManager.class);
    StorageBlobContentService contentService = mock(StorageBlobContentService.class);
    long maxBytes = 4L;
    when(blobManager.getBlob(BLOB_ID)).thenReturn(activeBlob("image/png", maxBytes + 1L));

    IllegalArgumentException error =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                materializer(blobManager, contentService, limits(maxBytes), Long.MAX_VALUE)
                    .materialize(
                        List.of(
                            new ProviderMessage(ProviderMessageRole.USER, List.of(IMAGE_RESOURCE))),
                        Set.of(ModelInputModality.IMAGE),
                        ALL_MEDIA));

    assertTrue(error.getMessage().contains("allowed inline range"), error.getMessage());
    verify(contentService, never()).readBlobContent(any(), anyLong(), any());
  }

  @Test
  void declaredSizeAtBoundaryIsAccepted() {
    StorageBlobManager blobManager = mock(StorageBlobManager.class);
    StorageBlobContentService contentService = mock(StorageBlobContentService.class);
    when(blobManager.getBlob(BLOB_ID)).thenReturn(activeBlob("image/png", BYTES.length));
    stubContent(contentService, BLOB_ID, "image/png", BYTES);

    ProviderImageBlock image =
        assertInstanceOf(
            ProviderImageBlock.class,
            materializer(blobManager, contentService, limits(BYTES.length), Long.MAX_VALUE)
                .materialize(
                    List.of(new ProviderMessage(ProviderMessageRole.USER, List.of(IMAGE_RESOURCE))),
                    Set.of(ModelInputModality.IMAGE),
                    ALL_MEDIA)
                .get(0)
                .contents()
                .get(1));

    assertEquals(IMAGE_DATA_URI, image.source());
  }

  @Test
  void actualBytesBeyondDeclaredSizeFailExplicitlyInsteadOfTruncating() {
    StorageBlobManager blobManager = mock(StorageBlobManager.class);
    StorageBlobContentService contentService = mock(StorageBlobContentService.class);
    when(blobManager.getBlob(BLOB_ID)).thenReturn(activeBlob("image/png", BYTES.length));
    // 读取到的实际字节数大于权威声明：损坏内容必须显式失败，绝不生成截断的 data URI。
    when(contentService.readBlobContent(
            eq(BLOB_ID), eq(defaultReaderLimits().maxBlobBytes()), any()))
        .thenReturn(
            new StorageBlobContent(BLOB_ID, new byte[] {0, 1, 2, 3}, "image/png", BYTES.length));

    IllegalStateException error =
        assertThrows(
            IllegalStateException.class,
            () ->
                materializer(blobManager, contentService)
                    .materialize(
                        List.of(
                            new ProviderMessage(ProviderMessageRole.USER, List.of(IMAGE_RESOURCE))),
                        Set.of(ModelInputModality.IMAGE),
                        ALL_MEDIA));

    assertTrue(error.getMessage().contains("length mismatch"), error.getMessage());
  }

  /** 意图：单次 request 的 data URI 字符总量是应用安全上限，重复引用与嵌套 tool 内容同样计入；超出时显式失败而非静默丢弃。 */
  @Test
  void requestInlineBudgetCountsRepeatedAndNestedOccurrences() {
    StorageBlobManager blobManager = mock(StorageBlobManager.class);
    StorageBlobContentService contentService = mock(StorageBlobContentService.class);
    when(blobManager.getBlob(BLOB_ID)).thenReturn(activeBlob("image/png", BYTES.length));
    stubContent(contentService, BLOB_ID, "image/png", BYTES);
    long singleDataUriChars =
        ProviderInlineBlobReader.estimatedDataUriChars("image/png", BYTES.length);

    // 预算只够一份 data URI：同一 Resource 的第二次出现（含嵌套 tool 结果）必须显式失败。
    ProviderResourceMaterializer materializer =
        materializer(blobManager, contentService, defaultReaderLimits(), singleDataUriChars);
    assertThrows(
        IllegalArgumentException.class,
        () ->
            materializer.materialize(
                List.of(
                    new ProviderMessage(ProviderMessageRole.USER, List.of(IMAGE_RESOURCE)),
                    new ProviderMessage(ProviderMessageRole.USER, List.of(IMAGE_RESOURCE))),
                Set.of(ModelInputModality.IMAGE),
                ALL_MEDIA));

    ProviderToolResultBlock nested =
        new ProviderToolResultBlock("call-1", "read", List.of(IMAGE_RESOURCE), false, "{}");
    assertThrows(
        IllegalArgumentException.class,
        () ->
            materializer.materialize(
                List.of(
                    new ProviderMessage(ProviderMessageRole.TOOL, List.of(nested)),
                    new ProviderMessage(ProviderMessageRole.TOOL, List.of(nested))),
                Set.of(ModelInputModality.IMAGE),
                ALL_MEDIA));

    // 预算足够时全部出现位置都成功内联，说明预算按每次 attempt 独立计算且不泄漏到后续调用。
    ProviderResourceMaterializer generous =
        materializer(blobManager, contentService, defaultReaderLimits(), 2L * singleDataUriChars);
    assertEquals(
        2,
        generous
            .materialize(
                List.of(
                    new ProviderMessage(ProviderMessageRole.USER, List.of(IMAGE_RESOURCE)),
                    new ProviderMessage(ProviderMessageRole.USER, List.of(IMAGE_RESOURCE))),
                Set.of(ModelInputModality.IMAGE),
                ALL_MEDIA)
            .size());
  }

  @Test
  void budgetExhaustedByEarlierResourceFailsRatherThanReturningPartialRequest() {
    StorageBlobManager blobManager = mock(StorageBlobManager.class);
    StorageBlobContentService contentService = mock(StorageBlobContentService.class);
    when(blobManager.getBlob(BLOB_ID)).thenReturn(activeBlob("image/png", BYTES.length));
    when(blobManager.getBlob(OTHER_BLOB_ID)).thenReturn(activeBlob("image/png", BYTES.length));
    stubContent(contentService, BLOB_ID, "image/png", BYTES);
    stubContent(contentService, OTHER_BLOB_ID, "image/png", BYTES);
    long singleDataUriChars =
        ProviderInlineBlobReader.estimatedDataUriChars("image/png", BYTES.length);
    ProviderResourceBlock otherResource =
        new ProviderResourceBlock(
            OTHER_FILE_TOKEN,
            "other.png",
            null,
            null,
            "other preview",
            ImageInputTier.ORIGINAL,
            null,
            null,
            null,
            null);

    IllegalArgumentException error =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                materializer(blobManager, contentService, defaultReaderLimits(), singleDataUriChars)
                    .materialize(
                        List.of(
                            new ProviderMessage(ProviderMessageRole.USER, List.of(IMAGE_RESOURCE)),
                            new ProviderMessage(ProviderMessageRole.USER, List.of(otherResource))),
                        Set.of(ModelInputModality.IMAGE),
                        ALL_MEDIA));

    assertTrue(error.getMessage().contains("must not exceed"), error.getMessage());
    // 超限的第二个 Blob 绝不触发读取：预算在读取前校验声明大小。
    verify(contentService, never())
        .readBlobContent(eq(OTHER_BLOB_ID), eq(defaultReaderLimits().maxBlobBytes()), any());
  }

  @Test
  void productionRequestInlineBudgetIsAtLeastSingleFileLimitInBase64() {
    // 生产常量必须能容纳单文件原始字节上限编码后的 data URI，否则任何最大文件都会必然失败。
    long singleFileDataUriChars =
        ProviderInlineBlobReader.estimatedDataUriChars(
            "image/png", ProviderInlineBlobReader.Limits.DEFAULT.maxBlobBytes());
    assertTrue(
        ProviderResourceMaterializer.MAX_REQUEST_INLINE_CHARS >= singleFileDataUriChars,
        "request 内联预算必须覆盖单文件上限：" + ProviderResourceMaterializer.MAX_REQUEST_INLINE_CHARS);
  }

  // ---------- 透传与顺序 ----------

  @Test
  void nonResourceBlocksPassThroughUnchanged() {
    ProviderTextBlock original = new ProviderTextBlock("plain text");
    List<ProviderMessage> materialized =
        materializer(mock(StorageBlobManager.class), mock(StorageBlobContentService.class))
            .materialize(
                List.of(new ProviderMessage(ProviderMessageRole.USER, List.of(original))),
                Set.of(),
                NO_MEDIA);

    assertSame(original, materialized.get(0).contents().get(0));
  }

  @Test
  void nestedTextResourceReconstructsToolResultWithMetadataAndOrder() {
    StorageBlobManager blobManager = mock(StorageBlobManager.class);
    StorageBlobContentService contentService = mock(StorageBlobContentService.class);
    ProviderResourceBlock resource =
        new ProviderResourceBlock(
            FILE_TOKEN, "scan.txt", null, null, "tiny preview", null, null, null, null, null);
    when(blobManager.getBlob(BLOB_ID)).thenReturn(activeBlob("text/plain", 42L));
    ProviderTextBlock before = new ProviderTextBlock("before");
    ProviderTextBlock after = new ProviderTextBlock("after");
    ProviderToolResultBlock original =
        new ProviderToolResultBlock(
            "call-text", "read", List.of(before, resource, after), true, "{\"source\":\"test\"}");

    ProviderMessage materializedMessage =
        materializer(blobManager, contentService)
            .materialize(
                List.of(new ProviderMessage(ProviderMessageRole.TOOL, List.of(original))),
                Set.of(ModelInputModality.TEXT),
                ALL_MEDIA)
            .get(0);

    ProviderToolResultBlock materialized =
        assertInstanceOf(ProviderToolResultBlock.class, materializedMessage.contents().get(0));
    assertNotSame(original, materialized);
    assertEquals("call-text", materialized.toolCallId());
    assertEquals("read", materialized.toolName());
    assertTrue(materialized.error());
    assertEquals("{\"source\":\"test\"}", materialized.detailsJson());
    assertSame(before, materialized.contents().get(0));
    assertEquals(
        "[Resource: scan.txt]\n"
            + "uri: "
            + SessionResourceUri.format(FILE_TOKEN)
            + "\n"
            + "mediaType: text/plain\n"
            + "size: 42\n"
            + "preview: tiny preview",
        ((ProviderTextBlock) materialized.contents().get(1)).text());
    assertSame(after, materialized.contents().get(2));
    verify(contentService, never()).readBlobContent(any(), anyLong(), any());
  }

  @Test
  void toolResultWithoutResourcesRetainsIdentityAndNestedBlockOrder() {
    ProviderTextBlock first = new ProviderTextBlock("first");
    ProviderTextBlock second = new ProviderTextBlock("second");
    ProviderToolResultBlock original =
        new ProviderToolResultBlock(
            "call-plain", "read", List.of(first, second), false, "{\"ok\":true}");

    ProviderToolResultBlock materialized =
        assertInstanceOf(
            ProviderToolResultBlock.class,
            materializer(mock(StorageBlobManager.class), mock(StorageBlobContentService.class))
                .materialize(
                    List.of(new ProviderMessage(ProviderMessageRole.TOOL, List.of(original))),
                    Set.of(),
                    NO_MEDIA)
                .get(0)
                .contents()
                .get(0));

    assertSame(original, materialized);
    assertSame(first, materialized.contents().get(0));
    assertSame(second, materialized.contents().get(1));
  }

  // ---------- assistant block metadata 透传 ----------

  /** Resource 物化不重建 assistant content block，也不改变四种协议的 block metadata。 */
  @ParameterizedTest
  @EnumSource(ProviderReplayFormat.class)
  void assistantBlockDataSurvivesMaterializationForEveryFormat(ProviderReplayFormat format) {
    ProviderBlockData data = blockData(format);
    ProviderTextBlock text = new ProviderTextBlock("answer", data);
    ProviderThinkingBlock thinking = new ProviderThinkingBlock("reasoning", data);
    ProviderMessage assistant =
        new ProviderMessage(ProviderMessageRole.ASSISTANT, List.of(text, thinking));

    ProviderMessage materialized = materialize(List.of(assistant), Set.of(), NO_MEDIA).get(0);

    assertSame(text, materialized.contents().get(0));
    assertSame(thinking, materialized.contents().get(1));
    assertSame(data, ((ProviderTextBlock) materialized.contents().get(0)).providerBlockData());
    assertSame(data, ((ProviderThinkingBlock) materialized.contents().get(1)).providerBlockData());
  }

  /** User Resource 与 assistant block metadata 混排时，消息顺序和原生 block metadata 都保持不变。 */
  @Test
  void mixedUserResourceAndAssistantBlocksPreserveOrderAndMetadata() {
    StorageBlobManager blobManager = mock(StorageBlobManager.class);
    StorageBlobContentService contentService = mock(StorageBlobContentService.class);
    when(blobManager.getBlob(BLOB_ID)).thenReturn(activeBlob("image/png", BYTES.length));
    stubContent(contentService, BLOB_ID, "image/png", BYTES);
    ProviderBlockData data = blockData(ProviderReplayFormat.OPENAI_CHAT);
    ProviderMessage assistant =
        new ProviderMessage(
            ProviderMessageRole.ASSISTANT,
            List.of(new ProviderTextBlock("answer", data), new ProviderThinkingBlock("reasoning")));

    List<ProviderMessage> materialized =
        materializer(blobManager, contentService)
            .materialize(
                List.of(
                    new ProviderMessage(ProviderMessageRole.USER, List.of(IMAGE_RESOURCE)),
                    assistant,
                    new ProviderMessage(ProviderMessageRole.USER, List.of(IMAGE_RESOURCE))),
                Set.of(ModelInputModality.IMAGE),
                ALL_MEDIA);

    assertEquals(3, materialized.size());
    assertEquals(ProviderMessageRole.USER, materialized.get(0).role());
    assertEquals(ProviderMessageRole.ASSISTANT, materialized.get(1).role());
    assertEquals(ProviderMessageRole.USER, materialized.get(2).role());
    assertEquals(
        IMAGE_DATA_URI, ((ProviderImageBlock) materialized.get(0).contents().get(1)).source());
    assertEquals(
        IMAGE_DATA_URI, ((ProviderImageBlock) materialized.get(2).contents().get(1)).source());
    assertSame(
        data, ((ProviderTextBlock) materialized.get(1).contents().get(0)).providerBlockData());
    assertEquals(2, materialized.get(1).contents().size());
  }

  // ---------- 构造 ----------

  @Test
  void rejectsNullDependenciesAndInvalidBudget() {
    StorageBlobManager blobManager = mock(StorageBlobManager.class);
    StorageBlobContentService contentService = mock(StorageBlobContentService.class);
    assertThrows(
        NullPointerException.class,
        () ->
            new ProviderResourceMaterializer(
                null,
                contentService,
                () -> ImageInputTier.P720,
                TestImageModelViews.of(contentService),
                fileGrants()));
    assertThrows(
        NullPointerException.class,
        () ->
            new ProviderResourceMaterializer(
                blobManager,
                null,
                () -> ImageInputTier.P720,
                TestImageModelViews.of(mock(StorageBlobContentService.class)),
                fileGrants()));
    assertThrows(
        NullPointerException.class,
        () ->
            new ProviderResourceMaterializer(
                    blobManager,
                    contentService,
                    () -> ImageInputTier.P720,
                    TestImageModelViews.of(contentService),
                    defaultReaderLimits(),
                    Ticker.systemTicker(),
                    1L,
                    fileGrants())
                .materialize(null, Set.of(), NO_MEDIA));
    assertThrows(
        NullPointerException.class,
        () -> materializer(blobManager, contentService).materialize(List.of(), null, NO_MEDIA));
    assertThrows(
        NullPointerException.class,
        () -> materializer(blobManager, contentService).materialize(List.of(), Set.of(), null));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new ProviderResourceMaterializer(
                blobManager,
                contentService,
                () -> ImageInputTier.P720,
                TestImageModelViews.of(contentService),
                defaultReaderLimits(),
                Ticker.systemTicker(),
                0L,
                fileGrants()));
  }

  // ---------- 测试基座 ----------

  private static ProviderResourceMaterializer materializer(
      StorageBlobManager blobManager, StorageBlobContentService contentService) {
    return new ProviderResourceMaterializer(
        blobManager,
        contentService,
        () -> ImageInputTier.P720,
        TestImageModelViews.of(contentService),
        fileGrants());
  }

  private static ProviderResourceMaterializer materializer(
      StorageBlobManager blobManager,
      StorageBlobContentService contentService,
      ProviderInlineBlobReader.Limits limits,
      long maxRequestInlineChars) {
    return new ProviderResourceMaterializer(
        blobManager,
        contentService,
        () -> ImageInputTier.P720,
        TestImageModelViews.of(contentService),
        limits,
        Ticker.systemTicker(),
        maxRequestInlineChars,
        fileGrants());
  }

  private static List<ProviderMessage> materialize(
      List<ProviderMessage> messages,
      Set<ModelInputModality> inputModalities,
      ProviderMediaCapabilities mediaCapabilities) {
    return materializer(mock(StorageBlobManager.class), mock(StorageBlobContentService.class))
        .materialize(messages, inputModalities, mediaCapabilities);
  }

  private static ProviderInlineBlobReader.Limits defaultReaderLimits() {
    return ProviderInlineBlobReader.Limits.DEFAULT;
  }

  /** 测试用上限：原始字节上限足够小，避免测试分配大对象。 */
  private static ProviderInlineBlobReader.Limits limits(long maxBlobBytes) {
    return new ProviderInlineBlobReader.Limits(maxBlobBytes, 1024L * 1024L, 4L * 1024L * 1024L, 2);
  }

  private static void stubContent(
      StorageBlobContentService contentService, Long blobId, String mediaType, byte[] bytes) {
    when(contentService.readBlobContent(eq(blobId), anyLong(), any()))
        .thenReturn(new StorageBlobContent(blobId, bytes, mediaType, bytes.length));
  }

  /** 单媒体 USER 投影用例基座：TOOL 位置不支持、USER 位置支持时，追加 USER 消息携带真实媒体块。 */
  private void assertProjectedNonImageUserMedia(String mediaType, ModelInputModality modality) {
    StorageBlobManager blobManager = mock(StorageBlobManager.class);
    StorageBlobContentService contentService = mock(StorageBlobContentService.class);
    Long blobId = BLOB_ID;
    StorageBlob blob = new StorageBlob();
    blob.setId(blobId);
    blob.setMediaType(mediaType);
    blob.setSizeBytes(BYTES.length);
    blob.setRefCount(1);
    when(blobManager.getBlob(blobId)).thenReturn(blob);
    stubContent(contentService, blobId, mediaType, BYTES);
    String expected = "data:" + mediaType + ";base64," + Base64.getEncoder().encodeToString(BYTES);
    ProviderToolResultBlock toolResult =
        new ProviderToolResultBlock(
            "call-media",
            "read",
            List.of(
                new ProviderResourceBlock(
                    FILE_TOKEN, "media.bin", null, null, "preview", null, null, null, null, null)),
            false,
            "{}");
    ProviderMediaCapabilities userOnly = new ProviderMediaCapabilities(Set.of(modality), Set.of());

    List<ProviderMessage> materialized =
        materializer(blobManager, contentService)
            .materialize(
                List.of(new ProviderMessage(ProviderMessageRole.TOOL, List.of(toolResult))),
                Set.of(modality),
                userOnly);

    assertEquals(2, materialized.size(), mediaType + " must append exactly one user media message");
    ProviderMessage userMedia = materialized.get(1);
    assertEquals(ProviderMessageRole.USER, userMedia.role());
    ProviderContentBlock media = userMedia.contents().get(1);
    String actualSource =
        switch (modality) {
          case AUDIO -> assertInstanceOf(ProviderAudioBlock.class, media).source();
          case VIDEO -> assertInstanceOf(ProviderVideoBlock.class, media).source();
          case DOCUMENT -> assertInstanceOf(ProviderDocumentBlock.class, media).source();
          default -> throw new IllegalStateException("unexpected projected modality " + modality);
        };
    assertEquals(expected, actualSource, mediaType + " must be inlined as real bytes");
  }

  private static ProviderBlockData blockData(ProviderReplayFormat format) {
    ProviderType providerType =
        switch (format) {
          case OPENAI_RESPONSES, OPENAI_CHAT -> ProviderType.OPENAI;
          case ANTHROPIC_MESSAGES -> ProviderType.ANTHROPIC;
          case GEMINI_CONTENT -> ProviderType.GOOGLE;
        };
    return new ProviderBlockData(
        format,
        new ProviderReplayAffinity(providerType, "test-provider", "test-model"),
        JsonMapper.builder().build().createObjectNode().put("opaque", format.name()));
  }

  private static StorageBlob activeBlob(String mediaType, long sizeBytes) {
    StorageBlob blob = new StorageBlob();
    blob.setId(BLOB_ID);
    blob.setMediaType(mediaType);
    blob.setSizeBytes(sizeBytes);
    blob.setWidth(1L);
    blob.setHeight(1L);
    blob.setRefCount(1);
    return blob;
  }
}
