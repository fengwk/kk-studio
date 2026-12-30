package fun.fengwk.kkstudio.platform.harness.tool.gateway;

import static fun.fengwk.kkstudio.platform.harness.HarnessTestIds.nextTestId;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.resource.ResourceRef;
import fun.fengwk.kkstudio.common.result.JsonResultContent;
import fun.fengwk.kkstudio.common.result.ResourceResultContent;
import fun.fengwk.kkstudio.common.result.TextArtifactMetadata;
import fun.fengwk.kkstudio.common.result.TextResultContent;
import fun.fengwk.kkstudio.harness.spi.ToolOutcomeMaterializationException;
import fun.fengwk.kkstudio.harness.tool.ToolResult;
import fun.fengwk.kkstudio.platform.harness.access.HarnessPlacementQuery;
import fun.fengwk.kkstudio.platform.storage.service.SessionBlobRefManager;
import fun.fengwk.kkstudio.platform.storage.service.StorageBlobManager;
import fun.fengwk.kkstudio.platform.storage.service.StorageFileGrants;
import fun.fengwk.kkstudio.platform.storage.service.StorageUploadService;
import fun.fengwk.kkstudio.platform.storage.service.model.StorageBlob;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** 物化只消费 READY upload 的数据库事实并返回稳定 ToolResult，不执行资源读取、对象上传或历史映射。 */
class GlobalStorageToolResultHistoryMaterializerTest {

  private static final String SHA256 = "a".repeat(64);

  @Test
  void consumesStagedTextAndReturnsStableResource() {
    Long sessionId = nextTestId();
    Long uploadId = nextTestId();
    Long blobId = 1234L;
    StorageUploadService uploadService = mock(StorageUploadService.class);
    StorageBlobManager blobManager = mock(StorageBlobManager.class);
    SessionBlobRefManager refManager = mock(SessionBlobRefManager.class);
    when(uploadService.lockReady(uploadId))
        .thenReturn(new StorageUploadService.ReadyUpload(blobId, "result.txt"));
    stubBlob(blobManager, blobId, "text/plain", 7L);
    GlobalStorageToolResultHistoryMaterializer materializer =
        materializer(uploadService, blobManager, refManager);
    ResourceResultContent staged =
        new ResourceResultContent(
            new ResourceRef(
                ResourceRef.blobUploadUri(uploadId), "text/plain", "untrusted.txt", 7L, SHA256),
            "preview",
            new TextArtifactMetadata(7, 1));

    ToolResult stable =
        materializer.materialize(
            sessionId, "tool", new ToolResult("call", List.of(staged), false, "{}"));
    ResourceResultContent content =
        assertInstanceOf(ResourceResultContent.class, stable.contents().getFirst());

    assertEquals(FILE_TOKEN, content.resource().fileToken());
    assertEquals("result.txt", content.resource().name());
    assertEquals(7L, content.resource().size());
    assertEquals(SHA256, content.resource().sha256());
    assertEquals("preview", content.preview());
    assertEquals(new TextArtifactMetadata(7, 1), content.textMetadata());
    assertEquals("call", stable.toolCallId());
    verify(refManager).retainRef(sessionId, blobId);
    verify(uploadService).delete(uploadId);
  }

  /** 后台 Tool 结果的存储验证失败转为物化失败，且不写 Session 引用。 */
  @Test
  void rejectsUnreadyUploadAsToolMaterializationFailure() {
    Long uploadId = nextTestId();
    StorageUploadService uploads = mock(StorageUploadService.class);
    StorageBlobManager blobs = mock(StorageBlobManager.class);
    SessionBlobRefManager refs = mock(SessionBlobRefManager.class);
    when(uploads.lockReady(uploadId))
        .thenThrow(DomainException.conflict("STORAGE_VERIFICATION", "pending"));
    ResourceResultContent staged =
        new ResourceResultContent(
            new ResourceRef(ResourceRef.blobUploadUri(uploadId), "text/plain", "x", 7L, SHA256));
    ToolOutcomeMaterializationException failure =
        assertThrows(
            ToolOutcomeMaterializationException.class,
            () ->
                materializer(uploads, blobs, refs)
                    .materialize(
                        nextTestId(),
                        "tool",
                        new ToolResult("call", List.of(staged), false, "{}")));
    assertEquals("uploaded resource is not ready for history", failure.getMessage());
    verifyNoInteractions(blobs, refs);
    verify(uploads, never()).delete(any());
  }

  /** 平台 read 授权的文件凭据复用为稳定结果，不消费上传、不读对象存储。 */
  @Test
  void reusesAuthorizedSessionBlobWithoutUpload() {
    Long sessionId = nextTestId();
    Long blobId = 1234L;
    StorageUploadService uploadService = mock(StorageUploadService.class);
    StorageBlobManager blobManager = mock(StorageBlobManager.class);
    SessionBlobRefManager refManager = mock(SessionBlobRefManager.class);
    stubBlob(blobManager, blobId, "image/png", 9L);
    GlobalStorageToolResultHistoryMaterializer materializer =
        materializer(uploadService, blobManager, refManager);
    ResourceResultContent sessionResource = sessionResource(FILE_TOKEN, "image/png", 9L, "preview");

    ToolResult stable =
        materializer.materialize(
            sessionId, "read", new ToolResult("call", List.of(sessionResource), false, "{}"));
    ResourceResultContent content =
        assertInstanceOf(ResourceResultContent.class, stable.contents().getFirst());

    assertEquals(FILE_TOKEN, content.resource().fileToken());
    assertEquals(FILE_TOKEN.toString(), content.resource().name());
    assertEquals("preview", content.preview());
    verify(refManager).retainRef(sessionId, blobId);
    verify(uploadService).lockUploads(List.of());
    verifyNoMoreInteractions(uploadService);
  }

  /** 无效文件凭据必须在读取元数据和增加引用之前拒绝。 */
  @Test
  void rejectsSessionResourceWithUnknownFileToken() {
    Long sessionId = nextTestId();
    Long blobId = 1234L;
    StorageUploadService uploadService = mock(StorageUploadService.class);
    StorageBlobManager blobManager = mock(StorageBlobManager.class);
    SessionBlobRefManager refManager = mock(SessionBlobRefManager.class);
    stubBlob(blobManager, blobId, "image/png", 9L);
    GlobalStorageToolResultHistoryMaterializer materializer =
        materializer(uploadService, blobManager, refManager);
    ResourceResultContent sessionResource =
        sessionResource(UNKNOWN_TOKEN, "image/png", 9L, "preview");

    ToolOutcomeMaterializationException error =
        assertThrows(
            ToolOutcomeMaterializationException.class,
            () ->
                materializer.materialize(
                    sessionId,
                    "read",
                    new ToolResult("call", List.of(sessionResource), false, "{}")));

    assertEquals("tool output references an unavailable resource", error.getMessage());
    verify(blobManager, never()).getBlob(any());
    verify(refManager, never()).retainRef(any(), any());
    verifyNoInteractions(uploadService);
  }

  /** 声明 MIME 与权威 Blob 不一致时拒绝，已暂存的引用由调用方事务回滚。 */
  @Test
  void rejectsSessionResourceWithMismatchedMetadata() {
    Long sessionId = nextTestId();
    Long blobId = 1234L;
    StorageUploadService uploadService = mock(StorageUploadService.class);
    StorageBlobManager blobManager = mock(StorageBlobManager.class);
    SessionBlobRefManager refManager = mock(SessionBlobRefManager.class);
    stubBlob(blobManager, blobId, "audio/mpeg", 9L);
    GlobalStorageToolResultHistoryMaterializer materializer =
        materializer(uploadService, blobManager, refManager);
    ResourceResultContent sessionResource = sessionResource(FILE_TOKEN, "image/png", 9L, "preview");

    ToolOutcomeMaterializationException error =
        assertThrows(
            ToolOutcomeMaterializationException.class,
            () ->
                materializer.materialize(
                    sessionId,
                    "read",
                    new ToolResult("call", List.of(sessionResource), false, "{}")));
    assertEquals("session resource failed integrity validation", error.getMessage());
    verify(refManager).retainRef(sessionId, blobId);
    verify(uploadService).lockUploads(List.of());
    verifyNoMoreInteractions(uploadService);
  }

  /** 意图：Session 资源只接受可送达模型的媒体类型；任意其它文件（如 CSV）一律拒绝。 */
  @Test
  void rejectsSessionResourceOfNonModelMediaType() {
    Long sessionId = nextTestId();
    Long blobId = 1234L;
    StorageUploadService uploadService = mock(StorageUploadService.class);
    StorageBlobManager blobManager = mock(StorageBlobManager.class);
    SessionBlobRefManager refManager = mock(SessionBlobRefManager.class);
    stubBlob(blobManager, blobId, "text/csv", 9L);
    GlobalStorageToolResultHistoryMaterializer materializer =
        materializer(uploadService, blobManager, refManager);
    ResourceResultContent sessionResource = sessionResource(FILE_TOKEN, "text/csv", 9L, "preview");

    ToolOutcomeMaterializationException error =
        assertThrows(
            ToolOutcomeMaterializationException.class,
            () ->
                materializer.materialize(
                    sessionId,
                    "read",
                    new ToolResult("call", List.of(sessionResource), false, "{}")));
    assertEquals("session resource is not a supported model media type", error.getMessage());
    verify(refManager).retainRef(sessionId, blobId);
    verify(uploadService).lockUploads(List.of());
    verifyNoMoreInteractions(uploadService);
  }

  @Test
  void rejectsUploadWithoutAuthoritativeFilename() {
    Long sessionId = nextTestId();
    Long uploadId = nextTestId();
    Long blobId = 1234L;
    StorageUploadService uploadService = mock(StorageUploadService.class);
    StorageBlobManager blobManager = mock(StorageBlobManager.class);
    SessionBlobRefManager refManager = mock(SessionBlobRefManager.class);
    when(uploadService.lockReady(uploadId))
        .thenReturn(new StorageUploadService.ReadyUpload(blobId, null));
    stubBlob(blobManager, blobId, "text/plain", 7L);
    GlobalStorageToolResultHistoryMaterializer materializer =
        materializer(uploadService, blobManager, refManager);
    ResourceResultContent staged =
        new ResourceResultContent(
            new ResourceRef(
                ResourceRef.blobUploadUri(uploadId), "text/plain", "untrusted.txt", 7L, SHA256));

    assertThrows(
        ToolOutcomeMaterializationException.class,
        () ->
            materializer.materialize(
                sessionId, "tool", new ToolResult("call", List.of(staged), false, "{}")));

    verify(refManager, never()).retainRef(any(), any());
    verify(uploadService, never()).delete(any());
  }

  /** 同一文件凭据出现在多处输出时，只增加一次 Session 引用。 */
  @Test
  void retainsResolvedTextAndJsonReferencesOnce() {
    Long sessionId = nextTestId();
    Long blobId = 1234L;
    StorageUploadService uploads = mock(StorageUploadService.class);
    StorageBlobManager blobs = mock(StorageBlobManager.class);
    SessionBlobRefManager refs = mock(SessionBlobRefManager.class);
    stubBlob(blobs, blobId, "image/png", 3L);
    String text = "See resource://files/" + FILE_TOKEN + " for the image.";
    String json = "{\"ref\":\"resource://files/" + FILE_TOKEN + "\"}";

    materializer(uploads, blobs, refs)
        .materialize(
            sessionId,
            "tool",
            new ToolResult(
                "call",
                List.of(new TextResultContent(text), new JsonResultContent(json)),
                false,
                "{}"));

    verify(refs).retainRef(sessionId, blobId);
  }

  @Test
  void rejectsUnknownFileTokenInTextBeforeBlobLookup() {
    Long sessionId = nextTestId();
    StorageBlobManager blobs = mock(StorageBlobManager.class);
    SessionBlobRefManager refs = mock(SessionBlobRefManager.class);
    String text = "See resource://files/" + UNKNOWN_TOKEN;

    assertThrows(
        ToolOutcomeMaterializationException.class,
        () ->
            materializer(mock(StorageUploadService.class), blobs, refs)
                .materialize(
                    sessionId,
                    "tool",
                    new ToolResult("call", List.of(new TextResultContent(text)), false, "{}")));

    verify(refs, never()).retainRef(any(), any());
    verifyNoInteractions(blobs);
  }

  @Test
  void rejectsUnknownFileTokenInJsonBeforeBlobLookup() {
    Long sessionId = nextTestId();
    StorageBlobManager blobs = mock(StorageBlobManager.class);
    SessionBlobRefManager refs = mock(SessionBlobRefManager.class);
    String json = "{\"resource\":\"resource://files/" + UNKNOWN_TOKEN + "\"}";

    assertThrows(
        ToolOutcomeMaterializationException.class,
        () ->
            materializer(mock(StorageUploadService.class), blobs, refs)
                .materialize(
                    sessionId,
                    "tool",
                    new ToolResult("call", List.of(new JsonResultContent(json)), false, "{}")));

    verify(refs, never()).retainRef(any(), any());
    verifyNoInteractions(blobs);
  }

  private static final UUID UNKNOWN_TOKEN = new UUID(1, 3);
  private static final UUID FILE_TOKEN = new UUID(1, 2);

  private static GlobalStorageToolResultHistoryMaterializer materializer(
      StorageUploadService uploadService,
      StorageBlobManager blobManager,
      SessionBlobRefManager refManager) {
    var grants = mock(StorageFileGrants.class);
    when(grants.resolveAll(Set.of(FILE_TOKEN))).thenReturn(Map.of(FILE_TOKEN, 1234L));
    when(grants.issue(1234L)).thenReturn(FILE_TOKEN);
    return new GlobalStorageToolResultHistoryMaterializer(
        uploadService,
        blobManager,
        refManager,
        mock(HarnessPlacementQuery.class),
        () -> 1024,
        grants);
  }

  private static void stubBlob(
      StorageBlobManager blobManager, Long blobId, String mediaType, long sizeBytes) {
    StorageBlob blob = new StorageBlob();
    blob.setId(blobId);
    blob.setRefCount(1);
    blob.setMediaType(mediaType);
    blob.setSizeBytes(sizeBytes);
    blob.setSha256(SHA256);
    when(blobManager.getBlob(blobId)).thenReturn(blob);
  }

  private static ResourceResultContent sessionResource(
      UUID token, String mediaType, long sizeBytes, String preview) {
    return new ResourceResultContent(
        new ResourceRef(
            ResourceRef.sessionResourceUri(token), mediaType, token.toString(), sizeBytes, SHA256),
        preview,
        null);
  }
}
