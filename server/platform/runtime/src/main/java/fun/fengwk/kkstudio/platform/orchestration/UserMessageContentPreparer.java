package fun.fengwk.kkstudio.platform.orchestration;

import fun.fengwk.kkstudio.common.error.DomainErrorCode;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.resource.ResourceUri;
import fun.fengwk.kkstudio.harness.api.command.NewThreadCommand;
import fun.fengwk.kkstudio.harness.api.command.UserMessageCommandPayload;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageContent;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageRole;
import fun.fengwk.kkstudio.harness.api.session.AttachmentMessageContent;
import fun.fengwk.kkstudio.harness.api.session.ResourceMessageContent;
import fun.fengwk.kkstudio.harness.api.session.TextMessageContent;
import fun.fengwk.kkstudio.harness.model.ImageInputTier;
import fun.fengwk.kkstudio.platform.harness.access.HarnessVisibility;
import fun.fengwk.kkstudio.platform.settings.ImageCountLimit;
import fun.fengwk.kkstudio.platform.storage.service.SessionBlobRefManager;
import fun.fengwk.kkstudio.platform.storage.service.StorageBlobManager;
import fun.fengwk.kkstudio.platform.storage.service.StorageUploadService;
import fun.fengwk.kkstudio.platform.storage.service.StorageUploadService.ReadyUpload;
import fun.fengwk.kkstudio.platform.storage.service.model.StorageBlob;
import fun.fengwk.kkstudio.platform.storage.service.model.StorageBlobState;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.function.IntSupplier;
import java.util.function.Supplier;

/** 在命令接受事务内按消息顺序校验资源并消费上传，仅为实际保留的附件建立 Session 持有。 */
public final class UserMessageContentPreparer {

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
      IntSupplier maxImagesPerRequest) {
    this.refManager = Objects.requireNonNull(refManager, "refManager");
    this.blobManager = Objects.requireNonNull(blobManager, "blobManager");
    this.uploadService = Objects.requireNonNull(uploadService, "uploadService");
    this.defaultImageTier = Objects.requireNonNull(defaultImageTier, "defaultImageTier");
    this.maxImagesPerRequest = Objects.requireNonNull(maxImagesPerRequest, "maxImagesPerRequest");
  }

  /** 每条用户消息独立应用系统和协议中更严格的图片上限。 */
  public List<NewThreadCommand> prepare(
      UUID userId, UUID sessionId, List<NewThreadCommand> commands, Integer protocolMaxImages) {
    Objects.requireNonNull(userId, "userId");
    Objects.requireNonNull(sessionId, "sessionId");
    Objects.requireNonNull(commands, "commands");
    List<UUID> uploadIds = attachmentUploadIds(commands);
    if (!uploadIds.isEmpty()) {
      uploadService.lockUploadsAndBlobs(uploadIds);
    }
    List<NewThreadCommand> prepared = new ArrayList<>(commands.size());
    for (NewThreadCommand command : commands) {
      if (!(command.payload() instanceof UserMessageCommandPayload user)) {
        prepared.add(command);
        continue;
      }
      AgentMessage message = user.message();
      int imageLimit =
          ImageCountLimit.effectiveLimit(maxImagesPerRequest.getAsInt(), protocolMaxImages);
      ImageLimitBudget imageBudget = new ImageLimitBudget(imageLimit);
      List<AgentMessageContent> contents = new ArrayList<>(message.contents().size());
      for (AgentMessageContent content : message.contents()) {
        if (content instanceof AttachmentMessageContent attachment) {
          ReadyUpload ready = lockReady(userId, attachment.uploadId());
          ResourceMessageContent resource = attachmentToResource(ready, attachment);
          if (imageBudget.keep(resource)) {
            refManager.retainRef(sessionId, ready.blobId());
            contents.add(resource);
          }
          // 超限上传也只可消费一次；保留项必须先取得 Session 引用再释放上传引用。
          uploadService.delete(attachment.uploadId());
        } else if (content instanceof ResourceMessageContent resource) {
          ResourceMessageContent owned = requireOwnedResource(sessionId, resource);
          if (imageBudget.keep(owned)) {
            contents.add(owned);
          }
        } else {
          if (content instanceof TextMessageContent text) {
            requireExistingReferencedResources(sessionId, text.text());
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
      prepared.add(
          new NewThreadCommand(
              new UserMessageCommandPayload(
                  new AgentMessage(AgentMessageRole.USER, contents),
                  user.identity(),
                  user.appendToTurnId(),
                  user.settings(),
                  user.preparationJson()),
              command.idempotencyKey(),
              command.requestHash()));
    }
    return List.copyOf(prepared);
  }

  private static List<UUID> attachmentUploadIds(List<NewThreadCommand> commands) {
    List<UUID> uploadIds = new ArrayList<>();
    for (NewThreadCommand command : commands) {
      if (command.payload() instanceof UserMessageCommandPayload user) {
        for (AgentMessageContent content : user.message().contents()) {
          if (content instanceof AttachmentMessageContent attachment) {
            uploadIds.add(attachment.uploadId());
          }
        }
      }
    }
    return uploadIds;
  }

  private ReadyUpload lockReady(UUID userId, UUID uploadId) {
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

    private boolean keep(ResourceMessageContent resource) {
      if (resource.imageTier() == null) {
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
      ReadyUpload ready, AttachmentMessageContent attachment) {
    return ResourceMessageContent.media(
        ready.blobId(),
        ready.filename(),
        null,
        imageTierForBlob(ready.blobId(), attachment.imageTier()),
        ready.originalWidth(),
        ready.originalHeight(),
        ready.storedWidth(),
        ready.storedHeight());
  }

  /** 自由文本中的资源 URI 只能引用当前 Session 已持有的 Blob。 */
  private void requireExistingReferencedResources(UUID sessionId, String text) {
    for (UUID blobId : ResourceUri.referencedFiles(text)) {
      if (!refManager.contains(sessionId, blobId)) {
        throw HarnessVisibility.notFound();
      }
      StorageBlob blob = blobManager.getBlob(blobId);
      if (blob == null || blob.getState() != StorageBlobState.ACTIVE) {
        throw HarnessVisibility.notFound();
      }
    }
  }

  /** RESOURCE 只复用当前 Session 已持有的 durable ref，不新增 retain，也不信任跨 Session blob id。 */
  private ResourceMessageContent requireOwnedResource(
      UUID sessionId, ResourceMessageContent resource) {
    if (!refManager.contains(sessionId, resource.blobId())) {
      throw HarnessVisibility.notFound();
    }
    ImageInputTier imageTier = imageTierForBlob(resource.blobId(), resource.imageTier());
    if (imageTier == resource.imageTier()) {
      return resource;
    }
    return ResourceMessageContent.media(
        resource.blobId(),
        resource.name(),
        resource.preview(),
        imageTier,
        resource.originalWidth(),
        resource.originalHeight(),
        resource.displayWidth(),
        resource.displayHeight());
  }

  /**
   * 只有图片媒体真正使用档位：wire 上的档位对 ATTACHMENT/RESOURCE 缺省即系统设置的默认档位，非图片媒体在这里收敛为 null，绝不持久化
   * 无意义的档位（音频、视频、PDF 与外部化文本都不携带档位）。
   */
  private ImageInputTier imageTierForBlob(UUID blobId, ImageInputTier requested) {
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
