package fun.fengwk.kkstudio.platform.orchestration;

import fun.fengwk.kkstudio.common.error.DomainErrorCode;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.resource.ResourceUri;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageContent;
import fun.fengwk.kkstudio.harness.api.session.AttachmentMessageContent;
import fun.fengwk.kkstudio.harness.api.session.ResourceMessageContent;
import fun.fengwk.kkstudio.harness.api.session.TextMessageContent;
import fun.fengwk.kkstudio.harness.model.ImageInputTier;
import fun.fengwk.kkstudio.platform.harness.access.HarnessVisibility;
import fun.fengwk.kkstudio.platform.settings.ImageCountLimit;
import fun.fengwk.kkstudio.platform.storage.service.SessionBlobRefManager;
import fun.fengwk.kkstudio.platform.storage.service.StorageBlobManager;
import fun.fengwk.kkstudio.platform.storage.service.StorageFileGrants;
import fun.fengwk.kkstudio.platform.storage.service.StorageUploadService;
import fun.fengwk.kkstudio.platform.storage.service.StorageUploadService.ReadyUpload;
import fun.fengwk.kkstudio.platform.storage.service.model.StorageBlob;
import fun.fengwk.kkstudio.platform.storage.service.model.StorageBlobState;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Objects;
import java.util.TreeSet;
import java.util.UUID;
import java.util.function.IntSupplier;
import java.util.function.Supplier;

/** 在命令接受事务内校验单条用户消息的资源并消费上传，仅为实际保留的附件建立 Session 持有。 */
public final class UserMessageContentPreparer {

  private final StorageFileGrants grants;
  private final SessionBlobRefManager refManager;
  private final StorageBlobManager blobManager;
  private final StorageUploadService uploadService;
  private final Supplier<ImageInputTier> defaultImageTier;
  private final IntSupplier maxImagesPerRequest;

  /**
   * @param defaultImageTier 未显式选择档位的图片使用的档位（系统设置 {@code storageMedia.imageTier} 的当前值）
   */
  public UserMessageContentPreparer(
      SessionBlobRefManager refManager,
      StorageBlobManager blobManager,
      StorageUploadService uploadService,
      Supplier<ImageInputTier> defaultImageTier,
      IntSupplier maxImagesPerRequest,
      StorageFileGrants grants) {
    this.grants = Objects.requireNonNull(grants, "grants");
    this.refManager = Objects.requireNonNull(refManager, "refManager");
    this.blobManager = Objects.requireNonNull(blobManager, "blobManager");
    this.uploadService = Objects.requireNonNull(uploadService, "uploadService");
    this.defaultImageTier = Objects.requireNonNull(defaultImageTier, "defaultImageTier");
    this.maxImagesPerRequest = Objects.requireNonNull(maxImagesPerRequest, "maxImagesPerRequest");
  }

  /** 用户消息应用系统和协议中更严格的图片上限。 */
  public AgentMessage prepare(
      Long userId, Long sessionId, AgentMessage message, Integer protocolMaxImages) {
    Objects.requireNonNull(userId, "userId");
    Objects.requireNonNull(sessionId, "sessionId");
    Objects.requireNonNull(message, "message");
    List<Long> uploadIds = attachmentUploadIds(message);
    var referenced = new LinkedHashMap<UUID, Long>();
    for (AgentMessageContent content : message.contents()) {
      if (content instanceof TextMessageContent text) {
        ResourceUri.referencedFiles(text.text())
            .forEach(token -> referenced.computeIfAbsent(token, this::resolve));
      } else if (content instanceof ResourceMessageContent resource) {
        referenced.computeIfAbsent(resource.fileToken(), this::resolve);
      }
    }
    var blobs = new TreeSet<Long>(referenced.values());
    if (!uploadIds.isEmpty()) {
      blobs.addAll(uploadService.lockUploads(uploadIds));
    }
    if (!blobs.isEmpty()) {
      blobManager.lockBlobs(blobs);
    }
    int imageLimit =
        ImageCountLimit.effectiveLimit(maxImagesPerRequest.getAsInt(), protocolMaxImages);
    ImageLimitBudget imageBudget = new ImageLimitBudget(imageLimit);
    List<AgentMessageContent> contents = new ArrayList<>(message.contents().size());
    for (AgentMessageContent content : message.contents()) {
      if (content instanceof AttachmentMessageContent attachment) {
        ReadyUpload ready = lockReady(userId, attachment.uploadId());
        ImageInputTier tier = imageTierForBlob(ready.blobId(), attachment.imageTier());
        if (imageBudget.keep(tier)) {
          refManager.retainRef(sessionId, ready.blobId());
          contents.add(attachmentToResource(ready, grants.issue(ready.blobId()), tier));
        }
        // 超限上传也只可消费一次；保留项必须先取得 Session 引用再释放上传引用。
        uploadService.delete(attachment.uploadId());
      } else if (content instanceof ResourceMessageContent resource) {
        Long blobId = referenced.get(resource.fileToken());
        requireActive(blobId);
        ResourceMessageContent owned =
            withToken(
                resource, resource.fileToken(), imageTierForBlob(blobId, resource.imageTier()));
        if (imageBudget.keep(owned.imageTier())) {
          refManager.retainRef(sessionId, blobId);
          contents.add(owned);
        }
      } else {
        if (content instanceof TextMessageContent text) {
          for (UUID token : ResourceUri.referencedFiles(text.text())) {
            Long blobId = referenced.get(token);
            requireActive(blobId);
            refManager.retainRef(sessionId, blobId);
          }
        }
        contents.add(content);
      }
    }
    if (imageBudget.dropped > 0) {
      contents.add(
          new TextMessageContent(
              "Image limit: kept the first "
                  + imageBudget.limit
                  + " images and omitted "
                  + imageBudget.dropped
                  + " additional image(s) from this message before saving it to history."));
    }
    return new AgentMessage(message.role(), contents);
  }

  private static List<Long> attachmentUploadIds(AgentMessage message) {
    List<Long> uploadIds = new ArrayList<>();
    for (AgentMessageContent content : message.contents()) {
      if (content instanceof AttachmentMessageContent attachment) {
        uploadIds.add(attachment.uploadId());
      }
    }
    return uploadIds;
  }

  private ReadyUpload lockReady(Long userId, Long uploadId) {
    try {
      return uploadService.lockReady(uploadId, userId);
    } catch (DomainException error) {
      if (error.code() != DomainErrorCode.NOT_FOUND || !"upload".equals(error.resource())) {
        throw error;
      }
      throw DomainException.validation("attachment", "Attachment upload cannot be consumed");
    }
  }

  private static final class ImageLimitBudget {
    private final int limit;
    private int kept;
    private int dropped;

    private ImageLimitBudget(int limit) {
      this.limit = limit;
    }

    private boolean keep(ImageInputTier tier) {
      if (tier == null) {
        return true;
      }
      if (kept < limit) {
        kept++;
        return true;
      }
      dropped++;
      return false;
    }
  }

  /** 瞬时 ATTACHMENT 换算为 durable RESOURCE：blobId/filename 只来自权威上传事实。 */
  private ResourceMessageContent attachmentToResource(
      ReadyUpload ready, UUID fileToken, ImageInputTier tier) {
    return ResourceMessageContent.media(
        fileToken,
        ready.filename(),
        null,
        tier,
        ready.originalWidth(),
        ready.originalHeight(),
        ready.storedWidth(),
        ready.storedHeight());
  }

  private Long resolve(UUID token) {
    return grants.resolve(token).orElseThrow(HarnessVisibility::notFound);
  }

  private void requireActive(Long blobId) {
    StorageBlob blob = blobManager.getBlob(blobId);
    if (blob == null || blob.getState() != StorageBlobState.ACTIVE) {
      throw HarnessVisibility.notFound();
    }
  }

  private static ResourceMessageContent withToken(
      ResourceMessageContent resource, UUID token, ImageInputTier tier) {
    if (tier == resource.imageTier()) {
      return resource;
    }
    return ResourceMessageContent.media(
        token,
        resource.name(),
        resource.preview(),
        tier,
        resource.originalWidth(),
        resource.originalHeight(),
        resource.displayWidth(),
        resource.displayHeight());
  }

  /**
   * 只有图片媒体真正使用档位：wire 上的档位对 ATTACHMENT/RESOURCE 缺省即系统设置的默认档位，非图片媒体在这里收敛为 null，绝不持久化
   * 无意义的档位（音频、视频、PDF 与外部化文本都不携带档位）。
   */
  private ImageInputTier imageTierForBlob(Long blobId, ImageInputTier requested) {
    StorageBlob blob = blobManager.getBlob(blobId);
    if (blob == null
        || blob.getState() != StorageBlobState.ACTIVE
        || blob.getMediaType() == null
        || !blob.getMediaType().startsWith("image/")) {
      return null;
    }
    return requested == null ? defaultImageTier.get() : requested;
  }
}
