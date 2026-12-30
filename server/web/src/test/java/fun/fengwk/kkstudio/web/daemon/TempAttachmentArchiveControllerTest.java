package fun.fengwk.kkstudio.web.daemon;

import static fun.fengwk.kkstudio.web.WebTestIds.nextId;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.orchestration.TempAttachmentArchiveService;
import fun.fengwk.kkstudio.platform.storage.service.StorageBlobContentService;

class TempAttachmentArchiveControllerTest {
  @Test
  void receiptArchiveEndpointsPreserveActorAndSessionScope() {
    var archives = mock(TempAttachmentArchiveService.class);
    var controller =
        new TempAttachmentArchiveController(archives, mock(StorageBlobContentService.class));
    var principal = mock(StudioPrincipal.class);
    Long actor = nextId();
    Long space = nextId();
    Long session = nextId();
    Long receipt = nextId();
    Long blob = nextId();
    when(principal.userId()).thenReturn(actor);
    when(archives.find(actor, space, session, receipt)).thenReturn(blob);
    when(archives.archive(actor, space, session, receipt)).thenReturn(blob);

    assertEquals(blob, controller.status(space, session, receipt, principal).blobId());
    assertEquals(blob, controller.archive(space, session, receipt, principal).blobId());
    verify(archives).find(actor, space, session, receipt);
    verify(archives).archive(actor, space, session, receipt);
  }
}
