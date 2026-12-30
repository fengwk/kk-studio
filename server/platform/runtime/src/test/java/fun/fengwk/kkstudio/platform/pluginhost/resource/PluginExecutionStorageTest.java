package fun.fengwk.kkstudio.platform.pluginhost.resource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.common.resource.ResourceRef;
import fun.fengwk.kkstudio.common.result.ResourceResultContent;
import fun.fengwk.kkstudio.common.result.ResultContent;
import fun.fengwk.kkstudio.common.result.TextResultContent;
import fun.fengwk.kkstudio.harness.spi.ToolResultHistoryMaterializer;
import fun.fengwk.kkstudio.harness.tool.ToolResult;
import fun.fengwk.kkstudio.platform.plugin.PluginResourceUnavailableException;
import fun.fengwk.kkstudio.platform.plugin.PluginTool;
import fun.fengwk.kkstudio.platform.pluginhost.PluginProperties;
import fun.fengwk.kkstudio.platform.storage.dto.StoragePresignedUrlDTO;
import fun.fengwk.kkstudio.platform.storage.dto.StorageUploadPendingDTO;
import fun.fengwk.kkstudio.platform.storage.dto.StorageUploadReadyDTO;
import fun.fengwk.kkstudio.platform.storage.service.StorageBlobManager;
import fun.fengwk.kkstudio.platform.storage.service.StorageFileGrants;
import fun.fengwk.kkstudio.platform.storage.service.StorageUploadService;
import fun.fengwk.kkstudio.platform.storage.service.model.StorageBlob;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

class PluginExecutionStorageTest {

  @Test
  void scopeRestrictsGatewaySigningToDeclaredInputsAtTheSameSession() throws Exception {
    StorageFileGrants refs = mock(StorageFileGrants.class);
    StorageBlobManager blobs = mock(StorageBlobManager.class);
    StorageUploadService uploads = mock(StorageUploadService.class);
    Long sessionId = 701L;
    Long inputId = 705L;
    UUID heldId = UUID.randomUUID();
    UUID otherId = UUID.randomUUID();
    when(uploads.lockReady(inputId))
        .thenReturn(new StorageUploadService.ReadyUpload(708L, "test.txt"));
    when(refs.resolve(heldId)).thenReturn(Optional.of(709L));
    when(blobs.presignOriginalUrl(708L))
        .thenReturn(StoragePresignedUrlDTO.builder().url("https://storage.test/input").build());
    when(blobs.presignOriginalUrl(709L))
        .thenReturn(StoragePresignedUrlDTO.builder().url("https://storage.test/held").build());
    PluginProperties properties = new PluginProperties();
    StoragePluginResourceGateway gateway =
        new StoragePluginResourceGateway(
            refs, blobs, uploads, properties, mock(RemoteMediaTransport.class));

    try (PluginResourceScope ignored = PluginResourceScope.enter(sessionId, Set.of(inputId))) {
      assertEquals(
          URI.create("https://storage.test/input"),
          gateway.resolveSessionResource(sessionId, ResourceRef.blobUploadUri(inputId)));
      assertThrows(
          PluginResourceUnavailableException.class,
          () -> gateway.resolveSessionResource(sessionId, ResourceRef.blobUploadUri(708L)));
      assertEquals(
          URI.create("https://storage.test/held"),
          gateway.resolveSessionResource(sessionId, "resource://files/" + heldId));
      assertThrows(
          PluginResourceUnavailableException.class,
          () -> gateway.resolveSessionResource(sessionId, "resource://files/" + otherId));
      assertThrows(
          PluginResourceUnavailableException.class,
          () -> gateway.resolveSessionResource(702L, ResourceRef.blobUploadUri(inputId)));
    } finally {
      gateway.close();
    }
    assertThrows(
        PluginResourceUnavailableException.class,
        () -> gateway.resolveSessionResource(sessionId, ResourceRef.blobUploadUri(inputId)));
    verify(uploads).lockReady(inputId);
    verify(refs).resolve(heldId);
    verify(refs).resolve(otherId);
    verifyNoMoreInteractions(uploads);
  }

  @Test
  void scopeRecordsOnlySuccessfulGatewayOutputAndCanBeSnapshotted() {
    Long sessionId = 701L;
    Long outputId = 706L;
    try (PluginResourceScope scope = PluginResourceScope.enter(sessionId, Set.of())) {
      PluginResourceScope.recordStagedOutput(outputId);
      assertTrue(scope.recordedStagedOutput(outputId));
      assertEquals(Set.of(outputId), scope.stagedOutputIds());
    }
  }

  @Test
  void projectsInlineContentWithoutChangingToolContentContract() {
    PluginExecutionStorage storage =
        new PluginExecutionStorage(
            mock(StorageUploadService.class),
            mock(StorageBlobManager.class),
            mock(ToolResultHistoryMaterializer.class),
            mock(StorageFileGrants.class));
    Long sessionId = 701L;
    PluginTool.Result result =
        new PluginTool.Result(List.of(new TextResultContent("hello")), false);

    try (PluginResourceScope ignored = PluginResourceScope.enter(sessionId, Set.of())) {
      assertEquals(
          List.of(Map.of("type", "text", "text", "hello")), storage.project(sessionId, result));
    }
  }

  @Test
  void reserveAndVerifyUsesS1CompletionAndAnActiveBlob() {
    StorageUploadService uploads = mock(StorageUploadService.class);
    StorageBlobManager blobs = mock(StorageBlobManager.class);
    PluginExecutionStorage storage =
        new PluginExecutionStorage(
            uploads,
            blobs,
            mock(ToolResultHistoryMaterializer.class),
            mock(StorageFileGrants.class));
    Long uploadId = 705L;
    Long blobId = 708L;
    String checksum = "a".repeat(64);
    StoragePresignedUrlDTO put =
        StoragePresignedUrlDTO.builder()
            .url("https://storage.test/put")
            .headers(Map.of("content-type", "application/octet-stream"))
            .build();
    when(uploads.reserveStaged(any()))
        .thenReturn(
            new StorageUploadPendingDTO(uploadId.toString(), put, null, null, null, null, null));
    when(uploads.complete(uploadId))
        .thenReturn(
            new StorageUploadReadyDTO(
                uploadId.toString(), blobId.toString(), null, null, null, null, null));
    StorageBlob blob = new StorageBlob();
    blob.setId(blobId);
    blob.setSizeBytes(4);
    blob.setSha256(checksum);
    // S1 completion is authoritative even when the media probe canonicalizes MIME.
    blob.setMediaType("image/png");
    blob.setRefCount(1);
    when(blobs.getBlob(blobId)).thenReturn(blob);

    PluginExecutionStorage.Upload reservation =
        storage.reserve("output.bin", "application/octet-stream", 4, checksum);

    assertEquals(uploadId, reservation.id());
    assertEquals("https://storage.test/put", reservation.url());
    assertEquals("application/octet-stream", reservation.headers().get("content-type"));
    storage.verify(uploadId);
    verify(blobs).getBlob(blobId);
    verify(uploads).reserveStaged(any());
    verify(uploads).complete(uploadId);
  }

  @Test
  void uploadRecordRejectsNullOrBlankUrl() {
    Long uploadId = 705L;
    IllegalArgumentException nullUrl =
        assertThrows(
            IllegalArgumentException.class,
            () -> new PluginExecutionStorage.Upload(uploadId, null, Map.of()));
    assertEquals("url must not be blank", nullUrl.getMessage());

    IllegalArgumentException blankUrl =
        assertThrows(
            IllegalArgumentException.class,
            () -> new PluginExecutionStorage.Upload(uploadId, "   ", Map.of()));
    assertEquals("url must not be blank", blankUrl.getMessage());
  }

  @Test
  void projectMaterializesStagedResourceAndUsesAuthoritativeDownloadFacts() {
    StorageUploadService uploads = mock(StorageUploadService.class);
    StorageBlobManager blobs = mock(StorageBlobManager.class);
    ToolResultHistoryMaterializer materializer = mock(ToolResultHistoryMaterializer.class);
    var grants = mock(StorageFileGrants.class);
    PluginExecutionStorage storage =
        new PluginExecutionStorage(uploads, blobs, materializer, grants);
    Long sessionId = 701L;
    Long uploadId = 705L;
    Long blobId = 708L;
    UUID token = UUID.randomUUID();
    when(grants.resolve(token)).thenReturn(Optional.of(blobId));
    String checksum = "b".repeat(64);
    ResourceResultContent stable =
        new ResourceResultContent(
            new ResourceRef(
                ResourceRef.sessionResourceUri(token), "image/png", "trusted.png", 3L, checksum));
    when(materializer.materialize(eq(sessionId), any(), any()))
        .thenReturn(new ToolResult("plugin-execution", List.of(stable), false, "{}"));
    StorageBlob blob = new StorageBlob();
    blob.setId(blobId);
    blob.setSizeBytes(3);
    blob.setSha256(checksum);
    blob.setMediaType("image/png");
    blob.setRefCount(1);
    when(blobs.getBlob(blobId)).thenReturn(blob);
    when(blobs.presignOriginalUrl(blobId))
        .thenReturn(
            StoragePresignedUrlDTO.builder()
                .url("https://storage.test/download")
                .headers(Map.of("x-signed", "header"))
                .build());
    ResourceResultContent staged =
        new ResourceResultContent(
            new ResourceRef(
                ResourceRef.blobUploadUri(uploadId),
                "image/png",
                "plugin-claim.png",
                3L,
                checksum));

    try (PluginResourceScope scope = PluginResourceScope.enter(sessionId, Set.of())) {
      PluginResourceScope.recordStagedOutput(uploadId);
      List<Map<String, Object>> projected =
          storage.project(sessionId, new PluginTool.Result(List.of(staged), false));
      assertEquals(
          Map.of(
              "type",
              "download",
              "url",
              "https://storage.test/download",
              "headers",
              Map.of("x-signed", "header"),
              "size",
              "3",
              "sha256",
              checksum,
              "mimeType",
              "image/png"),
          projected.getFirst());
      assertEquals(Set.of(uploadId), scope.stagedOutputIds());
    }
    verify(materializer).materialize(eq(sessionId), eq("plugin-execution"), any());
    verify(blobs).presignOriginalUrl(blobId);
  }

  /** 多个上传必须在一次物化中整体交接，才能按统一顺序锁定；下载项仍按插件给定顺序返回。 */
  @Test
  void projectHandsOverAllStagedResourcesInOneMaterialization() {
    StorageBlobManager blobs = mock(StorageBlobManager.class);
    ToolResultHistoryMaterializer materializer = mock(ToolResultHistoryMaterializer.class);
    var grants = mock(StorageFileGrants.class);
    PluginExecutionStorage storage =
        new PluginExecutionStorage(mock(StorageUploadService.class), blobs, materializer, grants);
    Long sessionId = 701L;
    List<ResultContent> staged = new ArrayList<>();
    List<ResultContent> stable = new ArrayList<>();
    try (PluginResourceScope ignored = PluginResourceScope.enter(sessionId, Set.of())) {
      for (int index = 0; index < 2; index++) {
        Long uploadId = 705L + index;
        Long blobId = 708L + index;
        UUID token = UUID.randomUUID();
        when(grants.resolve(token)).thenReturn(Optional.of(blobId));
        PluginResourceScope.recordStagedOutput(uploadId);
        staged.add(resource(ResourceRef.blobUploadUri(uploadId)));
        stable.add(resource(ResourceRef.sessionResourceUri(token)));
        StorageBlob blob = new StorageBlob();
        blob.setId(blobId);
        blob.setSizeBytes(1);
        blob.setSha256("a".repeat(64));
        blob.setMediaType("text/plain");
        blob.setRefCount(1);
        when(blobs.getBlob(blobId)).thenReturn(blob);
        when(blobs.presignOriginalUrl(blobId))
            .thenReturn(
                StoragePresignedUrlDTO.builder()
                    .url("https://storage.test/" + index)
                    .headers(Map.of())
                    .build());
      }
      ToolResult handover = new ToolResult("plugin-execution", staged, false, "{}");
      when(materializer.materialize(sessionId, "plugin-execution", handover))
          .thenReturn(new ToolResult("plugin-execution", stable, false, "{}"));

      List<Map<String, Object>> projected =
          storage.project(
              sessionId,
              new PluginTool.Result(
                  List.of(staged.get(0), new TextResultContent("between"), staged.get(1)), false));

      assertEquals("https://storage.test/0", projected.get(0).get("url"));
      assertEquals("between", projected.get(1).get("text"));
      assertEquals("https://storage.test/1", projected.get(2).get("url"));
      verify(materializer).materialize(any(), any(), any());
    }
  }

  private static ResourceResultContent resource(String uri) {
    return new ResourceResultContent(
        new ResourceRef(uri, "text/plain", "file.txt", 1L, "a".repeat(64)));
  }

  @Test
  void projectRejectsOwnerlessUploadNotRecordedByGateway() {
    PluginExecutionStorage storage =
        new PluginExecutionStorage(
            mock(StorageUploadService.class),
            mock(StorageBlobManager.class),
            mock(ToolResultHistoryMaterializer.class),
            mock(StorageFileGrants.class));
    Long sessionId = 701L;
    Long uploadId = 705L;
    var resource =
        new ResourceResultContent(
            new ResourceRef(
                ResourceRef.blobUploadUri(uploadId),
                "application/octet-stream",
                "file.bin",
                1L,
                "a".repeat(64)));

    try (PluginResourceScope ignored = PluginResourceScope.enter(sessionId, Set.of())) {
      assertThrows(
          IllegalArgumentException.class,
          () -> storage.project(sessionId, new PluginTool.Result(List.of(resource), false)));
    }
  }

  @Test
  void projectDoesNotSignAnUnrecognizedFileToken() {
    var blobs = mock(StorageBlobManager.class);
    var refs = mock(StorageFileGrants.class);
    var storage =
        new PluginExecutionStorage(
            mock(StorageUploadService.class),
            blobs,
            mock(ToolResultHistoryMaterializer.class),
            refs);
    Long session = 701L;
    UUID blob = UUID.randomUUID();
    when(refs.resolve(blob)).thenReturn(Optional.empty());
    var result =
        new PluginTool.Result(
            List.of(
                new ResourceResultContent(
                    new ResourceRef(
                        ResourceRef.sessionResourceUri(blob),
                        "application/octet-stream",
                        "other.bin",
                        1L,
                        "a".repeat(64)))),
            false);
    try (var scope = PluginResourceScope.enter(session, Set.of())) {
      assertThrows(IllegalArgumentException.class, () -> storage.project(session, result));
    }
    verify(refs).resolve(blob);
    verifyNoInteractions(blobs);
  }

  @Test
  void projectRequiresItsExecutionScope() {
    PluginExecutionStorage storage =
        new PluginExecutionStorage(
            mock(StorageUploadService.class),
            mock(StorageBlobManager.class),
            mock(ToolResultHistoryMaterializer.class),
            mock(StorageFileGrants.class));

    assertThrows(
        IllegalStateException.class,
        () -> storage.project(701L, new PluginTool.Result(List.of(), false)));
  }
}
