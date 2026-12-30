package fun.fengwk.kkstudio.platform.pluginhost.resource;

import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import fun.fengwk.kkstudio.common.hash.Sha256;
import fun.fengwk.kkstudio.common.number.DecimalLongs;
import fun.fengwk.kkstudio.common.resource.ResourceRef;
import fun.fengwk.kkstudio.common.result.JsonResultContent;
import fun.fengwk.kkstudio.common.result.ResourceResultContent;
import fun.fengwk.kkstudio.common.result.ResultContent;
import fun.fengwk.kkstudio.common.result.TextResultContent;
import fun.fengwk.kkstudio.harness.spi.ToolResultHistoryMaterializer;
import fun.fengwk.kkstudio.harness.tool.ToolResult;
import fun.fengwk.kkstudio.platform.plugin.PluginTool;
import fun.fengwk.kkstudio.platform.storage.dto.StoragePresignedUrlDTO;
import fun.fengwk.kkstudio.platform.storage.dto.StorageUploadPendingDTO;
import fun.fengwk.kkstudio.platform.storage.dto.StorageUploadReadyDTO;
import fun.fengwk.kkstudio.platform.storage.dto.StorageUploadReserveRequestDTO;
import fun.fengwk.kkstudio.platform.storage.service.StorageBlobManager;
import fun.fengwk.kkstudio.platform.storage.service.StorageFileGrants;
import fun.fengwk.kkstudio.platform.storage.service.StorageUploadService;
import fun.fengwk.kkstudio.platform.storage.service.model.StorageBlob;
import fun.fengwk.kkstudio.platform.storage.service.model.StorageBlobState;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** Storage boundary for synchronous plugin execution and its toolcli projection. */
@Component
public class PluginExecutionStorage {

  private final StorageUploadService uploadService;
  private final StorageBlobManager blobManager;
  private final ToolResultHistoryMaterializer materializer;
  private final StorageFileGrants fileGrants;

  public PluginExecutionStorage(
      StorageUploadService uploadService,
      StorageBlobManager blobManager,
      ToolResultHistoryMaterializer materializer,
      StorageFileGrants fileGrants) {
    this.uploadService = Objects.requireNonNull(uploadService, "uploadService");
    this.blobManager = Objects.requireNonNull(blobManager, "blobManager");
    this.materializer = Objects.requireNonNull(materializer, "materializer");
    this.fileGrants = Objects.requireNonNull(fileGrants, "fileGrants");
  }

  /** Reserve a trusted ownerless upload for an orchestration-side client PUT. */
  public Upload reserve(String name, String mediaType, long size, String sha256) {
    if (size < 0) {
      throw new IllegalArgumentException("size must not be negative");
    }
    String checksum = Sha256.requireHex(sha256, "sha256");
    StorageUploadReserveRequestDTO request = new StorageUploadReserveRequestDTO();
    request.setFilename(name);
    request.setMediaType(mediaType);
    request.setSizeBytes(size);
    request.setSha256(checksum);

    StorageUploadPendingDTO reserved = uploadService.reserveStaged(request);
    if (reserved == null) {
      throw new IllegalStateException("storage returned no upload reservation");
    }
    Long uploadId = parseId(reserved.getId(), "storage upload id");
    StoragePresignedUrlDTO put = reserved.getPresignedPut();
    if (put == null || put.getUrl() == null || put.getUrl().isBlank()) {
      throw new IllegalStateException("pending upload has no presigned PUT target");
    }
    return new Upload(uploadId, put.getUrl(), immutableHeaders(put.getHeaders()));
  }

  /** Complete and verify the object through StorageUploadService's S1 HEAD/checksum path. */
  public void verify(Long uploadId) {
    DecimalLongs.requirePositive(uploadId, "uploadId");
    StorageUploadReadyDTO ready = uploadService.complete(uploadId);
    if (ready == null) {
      throw new IllegalStateException("storage upload did not become READY");
    }
    Long blobId = parseId(ready.getBlobId(), "storage blob id");
    StorageBlob blob = blobManager.getBlob(blobId);
    if (blob == null || blob.getState() != StorageBlobState.ACTIVE) {
      throw new IllegalStateException("verified upload has no ACTIVE blob");
    }
  }

  /** Request asynchronous cleanup of an ownerless staged upload. */
  public void release(Long uploadId) {
    DecimalLongs.requirePositive(uploadId, "uploadId");
    uploadService.delete(uploadId);
  }

  /** Materialize authorized resources and project plugin contents to toolcli content entries. */
  @Transactional
  public List<Map<String, Object>> project(Long sessionId, PluginTool.Result result) {
    Objects.requireNonNull(sessionId, "sessionId");
    Objects.requireNonNull(result, "result");
    PluginResourceScope scope = PluginResourceScope.requireCurrent(sessionId);
    Iterator<ResultContent> materialized =
        materializeUploads(sessionId, scope, result.contents()).iterator();
    List<Map<String, Object>> projected = new ArrayList<>(result.contents().size());
    for (var content : result.contents()) {
      switch (content) {
        case TextResultContent text -> projected.add(Map.of("type", "text", "text", text.text()));
        case JsonResultContent json -> projected.add(Map.of("type", "text", "text", json.json()));
        case ResourceResultContent resource -> {
          ResourceRef ref = resource.resource();
          if (ref.blobUploadId() != null) {
            ref = ((ResourceResultContent) materialized.next()).resource();
          }
          if (ref.fileToken() == null) {
            throw new IllegalArgumentException("plugin result has no file token");
          }
          Long blobId =
              fileGrants
                  .resolve(ref.fileToken())
                  .orElseThrow(
                      () -> new IllegalArgumentException("plugin result has no active file grant"));
          projected.add(projectBlob(blobId));
        }
      }
    }
    return List.copyOf(projected);
  }

  /**
   * All uploads are handed over in one call so the materializer can lock them as one ordered set.
   */
  private List<ResultContent> materializeUploads(
      Long sessionId, PluginResourceScope scope, List<ResultContent> contents) {
    List<ResultContent> staged = new ArrayList<>();
    for (ResultContent content : contents) {
      if (content instanceof ResourceResultContent resource
          && resource.resource().blobUploadId() != null) {
        if (!scope.recordedStagedOutput(resource.resource().blobUploadId())) {
          throw new IllegalArgumentException("plugin result contains an unstaged upload");
        }
        staged.add(resource);
      }
    }
    if (staged.isEmpty()) {
      return List.of();
    }
    return materializer
        .materialize(
            sessionId, "plugin-execution", new ToolResult("plugin-execution", staged, false, "{}"))
        .contents();
  }

  private Map<String, Object> projectBlob(Long blobId) {
    // This output is for Temp, not model input: use authoritative facts for all Blob media types.
    StorageBlob blob = blobManager.getBlob(blobId);
    if (blob == null || blob.getState() != StorageBlobState.ACTIVE) {
      throw new IllegalStateException("materialized plugin resource is not ACTIVE");
    }
    StoragePresignedUrlDTO signed = blobManager.presignOriginalUrl(blobId);
    if (signed == null || signed.getUrl() == null || signed.getUrl().isBlank()) {
      throw new IllegalStateException("storage returned no download URL");
    }
    Map<String, Object> item = new LinkedHashMap<>();
    item.put("type", "download");
    item.put("url", signed.getUrl());
    item.put("headers", immutableHeaders(signed.getHeaders()));
    item.put("size", Long.toString(blob.getSizeBytes()));
    item.put("sha256", blob.getSha256());
    item.put("mimeType", blob.getMediaType());
    return Map.copyOf(item);
  }

  private static Long parseId(String value, String field) {
    try {
      return DecimalLongs.parsePositive(value, field);
    } catch (IllegalArgumentException error) {
      throw new IllegalStateException("storage returned an invalid " + field, error);
    }
  }

  private static Map<String, String> immutableHeaders(Map<String, String> headers) {
    return headers == null ? Map.of() : Map.copyOf(headers);
  }

  public record Upload(Long id, String url, Map<String, String> headers) {

    public Upload {
      DecimalLongs.requirePositive(id, "id");
      if (url == null || url.isBlank()) {
        throw new IllegalArgumentException("url must not be blank");
      }
      headers = Map.copyOf(headers);
    }
  }
}
