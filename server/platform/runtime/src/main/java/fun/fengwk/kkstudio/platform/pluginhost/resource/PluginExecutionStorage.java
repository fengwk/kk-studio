package fun.fengwk.kkstudio.platform.pluginhost.resource;

import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import fun.fengwk.kkstudio.common.hash.Sha256;
import fun.fengwk.kkstudio.common.resource.ResourceRef;
import fun.fengwk.kkstudio.common.result.BinaryResultContent;
import fun.fengwk.kkstudio.common.result.JsonResultContent;
import fun.fengwk.kkstudio.common.result.ResourceResultContent;
import fun.fengwk.kkstudio.common.result.ResultContent;
import fun.fengwk.kkstudio.common.result.TextResultContent;
import fun.fengwk.kkstudio.harness.spi.ToolResultHistoryMaterializer;
import fun.fengwk.kkstudio.harness.tool.ToolResult;
import fun.fengwk.kkstudio.platform.plugin.PluginTool;
import fun.fengwk.kkstudio.platform.storage.dto.StoragePresignedUrlDTO;
import fun.fengwk.kkstudio.platform.storage.dto.StorageUploadDTO;
import fun.fengwk.kkstudio.platform.storage.dto.StorageUploadPendingDTO;
import fun.fengwk.kkstudio.platform.storage.dto.StorageUploadReadyDTO;
import fun.fengwk.kkstudio.platform.storage.dto.StorageUploadReserveRequestDTO;
import fun.fengwk.kkstudio.platform.storage.service.SessionBlobRefManager;
import fun.fengwk.kkstudio.platform.storage.service.StorageBlobManager;
import fun.fengwk.kkstudio.platform.storage.service.StorageUploadService;
import fun.fengwk.kkstudio.platform.storage.service.model.StorageBlob;
import fun.fengwk.kkstudio.platform.storage.service.model.StorageBlobState;

import java.util.ArrayList;
import java.util.Base64;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/** Storage boundary for synchronous plugin execution and its toolcli projection. */
@Component
public class PluginExecutionStorage {

  private final StorageUploadService uploadService;
  private final StorageBlobManager blobManager;
  private final ToolResultHistoryMaterializer materializer;
  private final SessionBlobRefManager sessionRefs;

  public PluginExecutionStorage(
      StorageUploadService uploadService,
      StorageBlobManager blobManager,
      ToolResultHistoryMaterializer materializer,
      SessionBlobRefManager sessionRefs) {
    this.uploadService = Objects.requireNonNull(uploadService, "uploadService");
    this.blobManager = Objects.requireNonNull(blobManager, "blobManager");
    this.materializer = Objects.requireNonNull(materializer, "materializer");
    this.sessionRefs = Objects.requireNonNull(sessionRefs, "sessionRefs");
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

    StorageUploadDTO reserved = uploadService.reserveStaged(request);
    UUID uploadId = uploadId(reserved);
    if (reserved instanceof StorageUploadPendingDTO pending) {
      StoragePresignedUrlDTO put = pending.getPresignedPut();
      if (put == null || put.getUrl() == null || put.getUrl().isBlank()) {
        throw new IllegalStateException("pending upload has no presigned PUT target");
      }
      return new Upload(uploadId, put.getUrl(), immutableHeaders(put.getHeaders()));
    }
    if (reserved instanceof StorageUploadReadyDTO) {
      return new Upload(uploadId, null, Map.of());
    }
    throw new IllegalStateException("storage returned an unsupported upload state");
  }

  /** Complete and verify the object through StorageUploadService's S1 HEAD/checksum path. */
  public UUID verify(UUID uploadId) {
    Objects.requireNonNull(uploadId, "uploadId");
    StorageUploadDTO completed = uploadService.complete(uploadId);
    if (!(completed instanceof StorageUploadReadyDTO ready)) {
      throw new IllegalStateException("storage upload did not become READY");
    }
    UUID blobId = parseUuid(ready.getBlobId(), "storage blob id");
    StorageBlob blob = blobManager.getBlob(blobId);
    if (blob == null || blob.getState() != StorageBlobState.ACTIVE) {
      throw new IllegalStateException("verified upload has no ACTIVE blob");
    }
    return blobId;
  }

  /** Request asynchronous cleanup of an ownerless staged upload. */
  public void release(UUID uploadId) {
    Objects.requireNonNull(uploadId, "uploadId");
    uploadService.delete(uploadId);
  }

  /** Materialize authorized resources and project plugin contents to toolcli content entries. */
  @Transactional
  public List<Map<String, Object>> project(UUID sessionId, PluginTool.Result result) {
    Objects.requireNonNull(sessionId, "sessionId");
    Objects.requireNonNull(result, "result");
    PluginResourceScope scope = PluginResourceScope.requireCurrent(sessionId);
    Iterator<ResultContent> materialized =
        materializeUploads(sessionId, scope, result.contents()).iterator();
    List<Map<String, Object>> projected = new ArrayList<>(result.contents().size());
    for (var content : result.contents()) {
      if (content instanceof TextResultContent text) {
        projected.add(Map.of("type", "text", "text", text.text()));
      } else if (content instanceof JsonResultContent json) {
        projected.add(Map.of("type", "text", "text", json.json()));
      } else if (content instanceof BinaryResultContent binary) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("type", "binary");
        item.put("data", Base64.getEncoder().encodeToString(binary.content()));
        item.put("mimeType", binary.mediaType());
        projected.add(Map.copyOf(item));
      } else if (content instanceof ResourceResultContent resource) {
        ResourceRef ref = resource.resource();
        if (ref.blobUploadId() != null) {
          ref = ((ResourceResultContent) materialized.next()).resource();
        } else if (ref.sessionBlobId() == null) {
          throw new IllegalArgumentException(
              "plugin result resource must be staged or session-owned");
        } else if (!sessionRefs.contains(sessionId, ref.sessionBlobId())) {
          throw new IllegalArgumentException("plugin result is not held by the invocation session");
        }
        projected.add(projectBlob(ref.sessionBlobId()));
      } else {
        throw new IllegalArgumentException("unsupported plugin result content");
      }
    }
    return List.copyOf(projected);
  }

  /**
   * All uploads are handed over in one call so the materializer can lock them as one ordered set.
   */
  private List<ResultContent> materializeUploads(
      UUID sessionId, PluginResourceScope scope, List<ResultContent> contents) {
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

  private Map<String, Object> projectBlob(UUID blobId) {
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

  private static UUID uploadId(StorageUploadDTO upload) {
    if (upload instanceof StorageUploadPendingDTO pending) {
      return parseUuid(pending.getId(), "storage upload id");
    }
    if (upload instanceof StorageUploadReadyDTO ready) {
      return parseUuid(ready.getId(), "storage upload id");
    }
    throw new IllegalStateException("storage returned an unsupported upload state");
  }

  private static UUID parseUuid(String value, String field) {
    try {
      return UUID.fromString(Objects.requireNonNull(value, field));
    } catch (IllegalArgumentException error) {
      throw new IllegalStateException("storage returned an invalid " + field, error);
    }
  }

  private static Map<String, String> immutableHeaders(Map<String, String> headers) {
    return headers == null ? Map.of() : Map.copyOf(headers);
  }

  public record Upload(UUID id, String url, Map<String, String> headers) {

    public Upload {
      Objects.requireNonNull(id, "id");
      headers = Map.copyOf(headers);
    }
  }
}
