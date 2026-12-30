package fun.fengwk.kkstudio.web.daemon;

import static fun.fengwk.kkstudio.web.WebTestIds.nextId;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.orchestration.TempAttachmentArchiveService;
import fun.fengwk.kkstudio.platform.storage.ReadDeadline;
import fun.fengwk.kkstudio.platform.storage.service.StorageBlobContentService;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.function.Function;

class TempAttachmentArchiveControllerTest {
  private static final Long ACTOR = nextId();
  private static final Long SPACE = nextId();
  private static final Long SESSION = nextId();
  private static final Long RECEIPT = nextId();
  private static final Long BLOB = nextId();

  private final TempAttachmentArchiveService archives = mock(TempAttachmentArchiveService.class);
  private final StorageBlobContentService blobs = mock(StorageBlobContentService.class);
  private final StudioPrincipal principal = mock(StudioPrincipal.class);
  private final TempAttachmentArchiveController controller =
      new TempAttachmentArchiveController(archives, blobs);

  @BeforeEach
  void setUp() {
    when(principal.userId()).thenReturn(ACTOR);
  }

  @Test
  void receiptArchiveEndpointsPreserveActorAndSessionScope() {
    when(archives.find(ACTOR, SPACE, SESSION, RECEIPT)).thenReturn(null, BLOB);
    when(archives.archive(ACTOR, SPACE, SESSION, RECEIPT)).thenReturn(BLOB);

    assertFalse(controller.status(SPACE, SESSION, RECEIPT, principal).archived());
    assertTrue(controller.archive(SPACE, SESSION, RECEIPT, principal).archived());
    assertTrue(controller.status(SPACE, SESSION, RECEIPT, principal).archived());
    verify(archives, times(2)).find(ACTOR, SPACE, SESSION, RECEIPT);
    verify(archives).archive(ACTOR, SPACE, SESSION, RECEIPT);
  }

  @Test
  void downloadStreamsTheAuthorizedBlobNotTheReceiptNumber() throws Exception {
    byte[] bytes = "archived attachment".getBytes(StandardCharsets.UTF_8);
    when(archives.requireDownload(ACTOR, SPACE, SESSION, RECEIPT)).thenReturn(BLOB);
    when(blobs.withBlobStream(eq(BLOB), any(ReadDeadline.class), any()))
        .thenAnswer(
            invocation ->
                invocation
                    .<Function<InputStream, Void>>getArgument(2)
                    .apply(new ByteArrayInputStream(bytes)));

    var body = controller.download(SPACE, SESSION, RECEIPT, principal).getBody();
    var output = new ByteArrayOutputStream();
    body.writeTo(output);

    assertArrayEquals(bytes, output.toByteArray());
    verify(archives, times(2)).requireDownload(ACTOR, SPACE, SESSION, RECEIPT);
  }

  @Test
  void downloadRechecksReceiptAccessBeforeOpeningBlob() {
    var revoked = DomainException.notFound("session");
    when(archives.requireDownload(ACTOR, SPACE, SESSION, RECEIPT))
        .thenReturn(BLOB)
        .thenThrow(revoked);

    var body = controller.download(SPACE, SESSION, RECEIPT, principal).getBody();
    assertSame(
        revoked,
        assertThrows(DomainException.class, () -> body.writeTo(new ByteArrayOutputStream())));
    verifyNoInteractions(blobs);
  }
}
