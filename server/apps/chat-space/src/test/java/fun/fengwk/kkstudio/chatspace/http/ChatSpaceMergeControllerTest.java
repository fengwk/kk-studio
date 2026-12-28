package fun.fengwk.kkstudio.chatspace.http;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.chatspace.ChatSpaceMerges;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceMergeCreateDTO;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceMergeDTO;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceMergeStatus;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceMergeStatusDTO;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.platform.account.StudioPrincipal;

import java.util.UUID;

class ChatSpaceMergeControllerTest {
  @Test
  void delegatesStatusAndCanonicalUuidIdempotentStart() {
    ChatSpaceMerges merges = mock(ChatSpaceMerges.class);
    StudioPrincipal principal = mock(StudioPrincipal.class);
    UUID actor = UUID.randomUUID();
    UUID space = UUID.randomUUID();
    UUID target = UUID.randomUUID();
    UUID source = UUID.randomUUID();
    UUID sourceHead = UUID.randomUUID();
    UUID targetHead = UUID.randomUUID();
    UUID key = UUID.randomUUID();
    when(principal.userId()).thenReturn(actor);
    var create = new ChatSpaceMergeCreateDTO(source, sourceHead, targetHead, "Merge");
    var merge =
        new ChatSpaceMergeDTO(
            UUID.randomUUID(),
            source,
            target,
            ChatSpaceMergeStatus.PREPARING,
            "1".repeat(40),
            "2".repeat(40),
            null,
            null);
    var status = new ChatSpaceMergeStatusDTO(merge, null);
    when(merges.start(actor, space, target, key, create)).thenReturn(merge);
    when(merges.status(actor, space, target)).thenReturn(status);

    var controller = new ChatSpaceMergeController(merges);
    assertEquals(merge, controller.start(principal, space, target, key.toString(), create));
    assertEquals(status, controller.status(principal, space, target));
    verify(merges).start(actor, space, target, key, create);

    assertThrows(
        DomainException.class,
        () -> controller.start(principal, space, target, "not-a-uuid", create));
  }
}
