package fun.fengwk.kkstudio.platform.orchestration;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import fun.fengwk.kkstudio.common.hash.Sha256;
import fun.fengwk.kkstudio.common.resource.ResourceRef;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionCall;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionErrorCode;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionIdentity;
import fun.fengwk.kkstudio.platform.harness.access.ExecutionLookup.Execution;
import fun.fengwk.kkstudio.platform.storage.service.StorageBlobContentService;
import fun.fengwk.kkstudio.platform.storage.service.StorageBlobManager;
import fun.fengwk.kkstudio.platform.storage.service.StorageFileGrants;
import fun.fengwk.kkstudio.platform.storage.service.model.StorageBlob;
import fun.fengwk.kkstudio.platform.temp.ExecutionTempPublisher;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;

class ExecutionResourceDownloadTest {
  private final Execution execution = new Execution(2L, 3L, 4L, 5L, 6L, 7L, 8L, "/work", null);
  private final UUID token = new UUID(0, 1234);
  private final StorageFileGrants grants = mock(StorageFileGrants.class);
  private final StorageBlobManager blobs = mock(StorageBlobManager.class);
  private final StorageBlobContentService contents = mock(StorageBlobContentService.class);
  private final ExecutionTempPublisher publisher = mock(ExecutionTempPublisher.class);
  private final ObjectMapper json = new ObjectMapper();
  private final ExecutionOperations operations =
      new ExecutionOperations(
          id -> id.equals(1L) ? Optional.of(execution) : Optional.empty(),
          List.of(new ExecutionResourceDownload(grants, blobs, contents, publisher, json)));

  private ExecutionCall call(String uri) {
    return ExecutionCall.newBuilder()
        .setOperation("resource.download")
        .setExecution(
            ExecutionIdentity.newBuilder().setExecutionId(1).setControlId(2).setCwd("/work"))
        .addArgs(uri)
        .build();
  }

  @Test
  void rejectsWrongEnvironmentMalformedAndExpiredWithoutOpeningStorage() {
    String uri = ResourceRef.sessionResourceUri(token);
    assertEquals(
        ExecutionErrorCode.EXECUTION_FORBIDDEN,
        operations.handle(EnvironmentId.of(9L), call(uri)).getErrorCode());
    for (String arg :
        List.of(uri + "?x", uri.toUpperCase(), "https://example.org", "resource://files/1")) {
      assertEquals(
          ExecutionErrorCode.EXECUTION_INVALID_ARGUMENTS,
          operations.handle(EnvironmentId.of(8L), call(arg)).getErrorCode());
    }
    verifyNoInteractions(grants);
    assertEquals(
        ExecutionErrorCode.EXECUTION_FORBIDDEN,
        operations.handle(EnvironmentId.of(8L), call(uri)).getErrorCode());
    verifyNoInteractions(blobs, contents, publisher);
  }

  @Test
  void streamsToFrozenRootAndRechecksGrantBeforeCommit() {
    byte[] bytes = {1, 2, 3};
    var blob = new StorageBlob();
    blob.setRefCount(1);
    blob.setSizeBytes(bytes.length);
    blob.setMediaType("application/pdf");
    blob.setSha256(Sha256.hex(bytes));
    when(grants.resolve(token)).thenReturn(Optional.of(1001L));
    when(blobs.getBlob(1001L)).thenReturn(blob);
    when(contents.withBlobStream(eq(1001L), any(), any()))
        .thenAnswer(
            inv ->
                inv.<Function<InputStream, ?>>getArgument(2)
                    .apply(new ByteArrayInputStream(bytes)));
    String path = "/work/.kk-studio/temp/a/b/resource.pdf";
    when(publisher.publish(
            eq(execution.tempTarget()),
            eq("resource.pdf"),
            any(),
            eq(3L),
            eq(blob.getSha256()),
            eq("application/pdf")))
        .thenAnswer(
            inv -> {
              InputStream input = inv.getArgument(2);
              assertArrayEquals(bytes, input.readNBytes(3));
              assertEquals(-1, input.read());
              return new ExecutionTempPublisher.Publication(new UUID(0, 9), "resource.pdf", path);
            });
    var request = call(ResourceRef.sessionResourceUri(token));
    var result = operations.handle(EnvironmentId.of(8L), request);
    assertEquals(
        json.readTree(
            "{\"path\":\"" + path + "\",\"mediaType\":\"application/pdf\",\"sizeBytes\":3}"),
        json.readTree(result.getResultJson()));
    when(grants.resolve(token))
        .thenReturn(Optional.of(1001L))
        .thenReturn(Optional.of(1001L))
        .thenReturn(Optional.empty());
    var denied = operations.handle(EnvironmentId.of(8L), request);
    assertEquals(ExecutionErrorCode.EXECUTION_FORBIDDEN, denied.getErrorCode());
    assertTrue(denied.getResultJson().isEmpty());
  }
}
