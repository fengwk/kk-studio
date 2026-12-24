package fun.fengwk.kkstudio.chatspace;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

import org.junit.jupiter.api.Test;
import org.springframework.web.bind.annotation.RequestMapping;

import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceScheduleDraftDTO;
import fun.fengwk.kkstudio.chatspace.http.ChatSpaceScheduleController;
import fun.fengwk.kkstudio.common.error.DomainErrorCode;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.account.dto.StudioRole;

import java.util.UUID;

class ChatSpaceScheduleControllerTest {
  @Test
  void scheduleRoutesRequireCanonicalIdempotencyKeysAndVersions() {
    ChatSpaceSchedules service = mock(ChatSpaceSchedules.class);
    ChatSpaceScheduleDispatcher dispatcher = mock(ChatSpaceScheduleDispatcher.class);
    ChatSpaceScheduleController controller = new ChatSpaceScheduleController(service, dispatcher);
    StudioPrincipal actor = new StudioPrincipal(UUID.randomUUID(), "owner", StudioRole.USER);
    UUID spaceId = UUID.randomUUID();
    UUID scheduleId = UUID.randomUUID();
    ChatSpaceScheduleDraftDTO draft = null;

    DomainException badCreateKey =
        assertThrows(
            DomainException.class, () -> controller.create(actor, spaceId, "not-a-uuid", draft));
    DomainException badVersion =
        assertThrows(
            DomainException.class, () -> controller.delete(actor, spaceId, scheduleId, "01"));
    DomainException badRunKey =
        assertThrows(
            DomainException.class, () -> controller.run(actor, spaceId, scheduleId, "not-a-uuid"));

    assertEquals(DomainErrorCode.VALIDATION, badCreateKey.code());
    assertEquals(DomainErrorCode.VALIDATION, badVersion.code());
    assertEquals(DomainErrorCode.VALIDATION, badRunKey.code());
    assertEquals(
        "/api/chat-spaces/{spaceId}/schedules",
        ChatSpaceScheduleController.class.getAnnotation(RequestMapping.class).value()[0]);
    verifyNoInteractions(service);
  }
}
