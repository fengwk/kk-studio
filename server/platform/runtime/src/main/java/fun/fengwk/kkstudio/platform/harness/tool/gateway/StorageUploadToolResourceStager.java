package fun.fengwk.kkstudio.platform.harness.tool.gateway;

import fun.fengwk.kkstudio.common.resource.ResourceRef;
import fun.fengwk.kkstudio.platform.storage.service.StorageUploadService;

import java.io.ByteArrayInputStream;
import java.util.Objects;

/** 通过统一 storage upload staging 生命周期准备工具资源；未进入历史的上传由过期回收。 */
public final class StorageUploadToolResourceStager implements ToolResourceStager {

  private final StorageUploadService uploadService;

  public StorageUploadToolResourceStager(StorageUploadService uploadService) {
    this.uploadService = Objects.requireNonNull(uploadService, "uploadService");
  }

  @Override
  public ResourceRef stage(String mediaType, String name, byte[] content) {
    StorageUploadService.StagedUpload upload =
        uploadService.stage(name, mediaType, new ByteArrayInputStream(content), content.length);
    return new ResourceRef(
        ResourceRef.blobUploadUri(upload.uploadId()),
        upload.mediaType(),
        upload.filename(),
        upload.sizeBytes(),
        upload.sha256());
  }
}
