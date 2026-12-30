package fun.fengwk.kkstudio.platform.pluginhost.resource;

import fun.fengwk.kkstudio.common.error.DomainErrorCode;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.resource.ResourceRef;
import fun.fengwk.kkstudio.platform.plugin.PluginResourceUnavailableException;
import fun.fengwk.kkstudio.platform.plugin.resource.SessionResourceUri;
import fun.fengwk.kkstudio.platform.storage.dto.StoragePresignedUrlDTO;
import fun.fengwk.kkstudio.platform.storage.service.StorageBlobManager;
import fun.fengwk.kkstudio.platform.storage.service.StorageFileGrants;
import fun.fengwk.kkstudio.platform.storage.service.StorageUploadService;

import java.net.URI;
import java.util.UUID;

/** Resolve a file grant or a previously verified upload in this invocation, never a raw Blob ID. */
record PluginSessionResourceSigner(
    StorageFileGrants fileGrants, StorageBlobManager blobs, StorageUploadService uploads) {

  URI resolve(Long sessionId, String resourceUri) {
    if (sessionId == null || sessionId <= 0) {
      throw new PluginResourceUnavailableException(
          "session resource access requires an invocation session id");
    }
    Long uploadId = ResourceRef.blobUploadId(resourceUri);
    boolean verified = PluginResourceScope.isVerifiedInput(sessionId, uploadId);
    Long blobId;
    if (uploadId != null) {
      if (!verified) {
        throw new PluginResourceUnavailableException("upload not authorized for this invocation");
      }
      try {
        blobId = uploads.lockReady(uploadId).blobId();
      } catch (RuntimeException error) {
        throw new PluginResourceUnavailableException("cannot resolve verified upload", error);
      }
    } else {
      UUID token =
          SessionResourceUri.parse(resourceUri)
              .orElseThrow(
                  () ->
                      new PluginResourceUnavailableException(
                          "session resource uri must be resource://files/<fileToken>"));
      try {
        blobId = fileGrants.resolve(token).orElse(null);
      } catch (RuntimeException error) {
        throw new PluginResourceUnavailableException("cannot verify file grant", error);
      }
      if (blobId == null) {
        throw new PluginResourceUnavailableException("file grant is not active");
      }
    }
    StoragePresignedUrlDTO presigned;
    try {
      presigned = blobs.presignOriginalUrl(blobId);
    } catch (DomainException error) {
      if (error.code() != DomainErrorCode.NOT_FOUND || !"blob".equals(error.resource())) {
        throw error;
      }
      throw new PluginResourceUnavailableException(
          "session resource is no longer available", error);
    } catch (RuntimeException error) {
      throw new PluginResourceUnavailableException("cannot sign this session resource", error);
    }
    return PluginResourceUris.toHttpsUri(presigned == null ? null : presigned.getUrl());
  }
}
