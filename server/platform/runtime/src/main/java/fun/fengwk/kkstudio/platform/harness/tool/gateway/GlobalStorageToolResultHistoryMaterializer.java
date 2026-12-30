package fun.fengwk.kkstudio.platform.harness.tool.gateway;

import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import fun.fengwk.kkstudio.common.error.DomainErrorCode;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.resource.ResourceRef;
import fun.fengwk.kkstudio.common.resource.ResourceUri;
import fun.fengwk.kkstudio.common.result.JsonResultContent;
import fun.fengwk.kkstudio.common.result.ResourceResultContent;
import fun.fengwk.kkstudio.common.result.ResultContent;
import fun.fengwk.kkstudio.common.result.TextResultContent;
import fun.fengwk.kkstudio.common.result.ToolOutputLimit;
import fun.fengwk.kkstudio.harness.spi.ToolOutcomeMaterializationException;
import fun.fengwk.kkstudio.harness.spi.ToolResultHistoryMaterializer;
import fun.fengwk.kkstudio.harness.tool.ToolResult;
import fun.fengwk.kkstudio.platform.harness.access.HarnessPlacementQuery;
import fun.fengwk.kkstudio.platform.storage.service.SessionBlobRefManager;
import fun.fengwk.kkstudio.platform.storage.service.StorageBlobManager;
import fun.fengwk.kkstudio.platform.storage.service.StorageFileGrants;
import fun.fengwk.kkstudio.platform.storage.service.StorageUploadService;
import fun.fengwk.kkstudio.platform.storage.service.model.StorageBlob;
import fun.fengwk.kkstudio.platform.storage.service.model.StorageBlobState;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.IntSupplier;

/**
 * 基于全局 Blob 存储的 {@link ToolResultHistoryMaterializer}。
 *
 * <p>在单工具 terminal 的同一 store 事务内：
 *
 * <ul>
 *   <li>只接受 Gateway 已准备的 {@code blob-upload} 或已授权的 Resource 引用，不执行对象 I/O；
 *   <li>上传引用走 {@code lockReady → 校验权威事实 → retainRef → delete} 原子转移；
 *   <li>结果为稳定的 {@link ToolResult}：Resource 只携带 {@code resource://files/<fileToken>}，绝不保留临时 upload
 *       URI；
 *   <li>任一项确定性校验失败抛 {@link ToolOutcomeMaterializationException} 并整体回滚，绝不产生部分 history。
 * </ul>
 */
public class GlobalStorageToolResultHistoryMaterializer implements ToolResultHistoryMaterializer {

  private final StorageUploadService uploadService;
  private final StorageBlobManager blobManager;
  private final SessionBlobRefManager refManager;
  private final HarnessPlacementQuery sessions;
  private final IntSupplier outputLimitBytes;
  private final StorageFileGrants fileGrants;

  public GlobalStorageToolResultHistoryMaterializer(
      StorageUploadService uploadService,
      StorageBlobManager blobManager,
      SessionBlobRefManager refManager,
      HarnessPlacementQuery sessions,
      IntSupplier outputLimitBytes,
      StorageFileGrants fileGrants) {
    this.fileGrants = Objects.requireNonNull(fileGrants, "fileGrants");
    this.uploadService = Objects.requireNonNull(uploadService, "uploadService");
    this.blobManager = Objects.requireNonNull(blobManager, "blobManager");
    this.refManager = Objects.requireNonNull(refManager, "refManager");
    this.sessions = Objects.requireNonNull(sessions, "sessions");
    this.outputLimitBytes = Objects.requireNonNull(outputLimitBytes, "outputLimitBytes");
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public ToolResult materialize(Long sessionId, String toolName, ToolResult result) {
    Objects.requireNonNull(sessionId, "sessionId");
    Objects.requireNonNull(toolName, "toolName");
    Objects.requireNonNull(result, "result");
    int maxOutputBytes = outputLimitBytes.getAsInt();
    List<ResultContent> source = result.contents();
    Map<UUID, Long> links = lockInputs(sessionId, result);
    for (Long blobId : links.values().stream().distinct().sorted().toList()) {
      StorageBlob blob = blobManager.getBlob(blobId);
      if (blob == null || blob.getState() != StorageBlobState.ACTIVE) {
        throw new ToolOutcomeMaterializationException(
            "tool output references an unavailable resource");
      }
      refManager.retainRef(sessionId, blobId);
    }
    List<ResultContent> stable = new ArrayList<>(source.size());
    for (ResultContent content : source) {
      switch (content) {
        case TextResultContent text -> stable.add(text);
        case JsonResultContent json -> stable.add(json);
        case ResourceResultContent resource -> stable.add(
            stableResource(sessionId, resource, maxOutputBytes, links));
      }
    }
    return new ToolResult(
        result.toolCallId(), List.copyOf(stable), result.error(), result.detailsJson());
  }

  /** 引用行外键会锁定 Session 行；按 Session、上传、Blob 的顺序取得锁。 */
  private Map<UUID, Long> lockInputs(Long sessionId, ToolResult result) {
    List<Long> uploadIds = new ArrayList<>();
    Set<UUID> tokens = new HashSet<>(ResourceUri.referencedFiles(result.detailsJson()));
    for (ResultContent content : result.contents()) {
      switch (content) {
        case TextResultContent text -> tokens.addAll(ResourceUri.referencedFiles(text.text()));
        case JsonResultContent json -> tokens.addAll(ResourceUri.referencedFiles(json.json()));
        case ResourceResultContent resource -> {
          ResourceRef ref = resource.resource();
          if (ref.blobUploadId() != null) {
            uploadIds.add(ref.blobUploadId());
          } else if (ref.fileToken() != null) {
            tokens.add(ref.fileToken());
          }
          if (resource.preview() != null) {
            tokens.addAll(ResourceUri.referencedFiles(resource.preview()));
          }
        }
      }
    }
    Map<UUID, Long> links = fileGrants.resolveAll(tokens);
    if (links.size() != tokens.size()) {
      throw new ToolOutcomeMaterializationException(
          "tool output references an unavailable resource");
    }
    if (uploadIds.isEmpty() && tokens.isEmpty()) {
      return links;
    }
    sessions.lockSession(sessionId);
    Set<Long> blobs = new HashSet<>(uploadService.lockUploads(uploadIds));
    blobs.addAll(links.values());
    if (!blobs.isEmpty()) {
      blobManager.lockBlobs(blobs);
    }
    // A grant may have been invalidated while waiting for the Blob lock.
    if (!links.equals(fileGrants.resolveAll(tokens))) {
      throw new ToolOutcomeMaterializationException(
          "tool output references an unavailable resource");
    }
    return links;
  }

  private ResourceResultContent stableResource(
      Long sessionId, ResourceResultContent resource, int maxOutputBytes, Map<UUID, Long> links) {
    ResourceRef ref = resource.resource();
    if (ref.fileToken() != null) {
      return reuseSessionResource(resource, links.get(ref.fileToken()));
    }
    if (ref.blobUploadId() != null) {
      return consumeUploadedResource(sessionId, resource, maxOutputBytes);
    }
    throw new ToolOutcomeMaterializationException(
        "tool resource must be staged or an authorized session resource");
  }

  /**
   * 消费一个由 Daemon 直传的上传：在同一事务内把它原子转移为 Session 引用。
   *
   * <p>顺序固定为 {@code lockReady → 校验 blob 权威事实与文件名 → retainRef → delete}：新 owner 建立之前拒绝任何无效输入，
   * 任一步失败都让调用方 事务整体回滚，绝不产生部分 history 或悬空引用。
   */
  private ResourceResultContent consumeUploadedResource(
      Long sessionId, ResourceResultContent resource, int maxOutputBytes) {
    ResourceRef ref = resource.resource();
    Long uploadId = ref.blobUploadId();
    if (ref.size() == null || ref.sha256() == null) {
      throw new ToolOutcomeMaterializationException(
          "uploaded resource must declare size and sha256");
    }
    if (ref.size() > maxOutputBytes) {
      throw new ToolOutcomeMaterializationException(
          ToolOutputLimit.exceededMessage(ref.size(), maxOutputBytes));
    }
    StorageUploadService.ReadyUpload ready;
    try {
      ready = uploadService.lockReady(uploadId);
    } catch (DomainException error) {
      if ((error.code() == DomainErrorCode.NOT_FOUND && "upload".equals(error.resource()))
          || (error.code() == DomainErrorCode.CONFLICT
              && "STORAGE_VERIFICATION".equals(error.reason()))) {
        throw new ToolOutcomeMaterializationException("uploaded resource is not ready for history");
      }
      throw error;
    }
    StorageBlob blob = blobManager.getBlob(ready.blobId());
    if (blob == null
        || blob.getState() != StorageBlobState.ACTIVE
        || !ref.mediaType().equals(blob.getMediaType())
        || ref.size() != blob.getSizeBytes()
        || !ref.sha256().equals(blob.getSha256())) {
      throw new ToolOutcomeMaterializationException(
          "uploaded resource failed integrity validation");
    }
    String filename = ready.filename();
    if (filename == null || filename.isBlank()) {
      throw new ToolOutcomeMaterializationException(
          "uploaded resource has no authoritative filename");
    }
    if (resource.textMetadata() != null
        && resource.textMetadata().totalBytes() != blob.getSizeBytes()) {
      throw new ToolOutcomeMaterializationException(
          "text artifact metadata failed integrity validation");
    }
    refManager.retainRef(sessionId, ready.blobId());
    uploadService.delete(uploadId);
    return new ResourceResultContent(
        stableRef(blob, filename, fileGrants.issue(ready.blobId())),
        resource.preview(),
        resource.textMetadata());
  }

  /** 复用有效正式链接，校验与权威 Blob 信息一致，不访问对象存储。 */
  private ResourceResultContent reuseSessionResource(ResourceResultContent resource, Long blobId) {
    ResourceRef ref = resource.resource();
    if (ref.size() == null || ref.sha256() == null) {
      throw new ToolOutcomeMaterializationException(
          "session resource must declare size and sha256");
    }
    if (resource.textMetadata() != null) {
      throw new ToolOutcomeMaterializationException(
          "session media resource must not declare text metadata");
    }
    StorageBlob blob = blobManager.getBlob(blobId);
    if (blob == null
        || blob.getState() != StorageBlobState.ACTIVE
        || !ref.mediaType().equals(blob.getMediaType())
        || ref.size() != blob.getSizeBytes()
        || !ref.sha256().equals(blob.getSha256())) {
      throw new ToolOutcomeMaterializationException("session resource failed integrity validation");
    }
    if (!isSupportedReadMedia(blob.getMediaType())) {
      throw new ToolOutcomeMaterializationException(
          "session resource is not a supported model media type");
    }
    if (ref.name() == null || ref.name().isBlank()) {
      throw new ToolOutcomeMaterializationException(
          "session resource must declare a durable filename");
    }
    return new ResourceResultContent(
        stableRef(blob, ref.name(), ref.fileToken()), resource.preview(), null);
  }

  private static ResourceRef stableRef(StorageBlob blob, String filename, UUID fileToken) {
    return new ResourceRef(
        ResourceRef.sessionResourceUri(fileToken),
        blob.getMediaType(),
        filename,
        blob.getSizeBytes(),
        blob.getSha256());
  }

  /** 可作为模型输入的媒体类型：图片、音频、视频与 PDF 文档。 */
  private static boolean isSupportedReadMedia(String mediaType) {
    if (mediaType == null) {
      return false;
    }
    return mediaType.startsWith("image/")
        || mediaType.startsWith("audio/")
        || mediaType.startsWith("video/")
        || "application/pdf".equals(mediaType);
  }
}
