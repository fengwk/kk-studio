package fun.fengwk.kkstudio.platform.harness.model;

import static fun.fengwk.kkstudio.platform.harness.HarnessTestIds.nextTestId;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import fun.fengwk.kkstudio.harness.model.ImageInputTier;
import fun.fengwk.kkstudio.platform.storage.ReadDeadline;
import fun.fengwk.kkstudio.platform.storage.service.StorageBlobContentService;
import fun.fengwk.kkstudio.platform.storage.service.model.StorageBlobContent;

import java.time.Duration;
import java.util.HashMap;
import java.util.Map;

/** 不依赖数据库与对象存储的模型视图：原图直通，其他档位按真实规则缩放并把视图字节登记到同一个内容桩。 */
public final class TestImageModelViews {

  private TestImageModelViews() {}

  public static ProviderImageModelViewService of(StorageBlobContentService contentService) {
    Map<String, ProviderImageModelViewService.ModelView> views = new HashMap<>();
    ProviderImageModelViewService service = mock(ProviderImageModelViewService.class);
    when(service.resolveForInline(any(), anyString(), anyLong(), any(), any(), any()))
        .thenAnswer(
            call -> {
              Long blobId = call.getArgument(0);
              ImageInputTier tier = call.getArgument(3);
              if (tier.isOriginal()) {
                // 原图视图与存储字节完全相同；物化测试可以使用非图片字节验证读取与预算。
                return new ProviderImageModelViewService.ResolvedView(
                    new ProviderImageModelViewService.ModelView(
                        blobId, call.getArgument(1), call.getArgument(2), 1, 1, 1, 1, false),
                    null);
              }
              String key = blobId + "/" + tier.wireName();
              ProviderImageModelViewService.ModelView known = views.get(key);
              if (known != null) {
                return new ProviderImageModelViewService.ResolvedView(known, null);
              }
              ProviderImageModelViewService.ModelView view =
                  create(contentService, key, blobId, call.getArgument(1), tier);
              views.put(key, view);
              return new ProviderImageModelViewService.ResolvedView(view, null);
            });
    return service;
  }

  private static ProviderImageModelViewService.ModelView create(
      StorageBlobContentService contentService,
      String key,
      Long blobId,
      String mediaType,
      ImageInputTier tier) {
    long maxBytes = ProviderResourceMaterializer.maxInlineBlobBytes();
    byte[] source =
        contentService
            .readBlobContent(blobId, maxBytes, ReadDeadline.after(Duration.ofSeconds(30)))
            .getBytes();
    ProviderImageScaler.Scaled scaled =
        ProviderImageScaler.scale(mediaType, source, tier, maxBytes);
    Long viewId = scaled.resized() ? nextTestId() : blobId;
    if (scaled.resized()) {
      doReturn(
              new StorageBlobContent(
                  viewId, scaled.bytes(), scaled.mediaType(), scaled.bytes().length))
          .when(contentService)
          .readBlobContent(eq(viewId), anyLong(), any());
    }
    return new ProviderImageModelViewService.ModelView(
        viewId,
        scaled.mediaType(),
        scaled.bytes().length,
        scaled.originalWidth(),
        scaled.originalHeight(),
        scaled.width(),
        scaled.height(),
        scaled.resized());
  }
}
