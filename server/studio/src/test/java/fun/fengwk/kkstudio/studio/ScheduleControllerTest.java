package fun.fengwk.kkstudio.studio;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

import org.junit.jupiter.api.Test;
import org.springframework.web.bind.annotation.RequestMapping;

import fun.fengwk.kkstudio.common.error.DomainErrorCode;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.account.role.StudioRole;
import fun.fengwk.kkstudio.studio.dto.ScheduleDraftDTO;
import fun.fengwk.kkstudio.studio.http.ScheduleController;

class ScheduleControllerTest {
  @Test
  void scheduleRoutesRequireCanonicalIdempotencyKeysAndVersions() {
    Schedules service = mock(Schedules.class);
    ScheduleDispatcher dispatcher = mock(ScheduleDispatcher.class);
    ScheduleController controller = new ScheduleController(service, dispatcher);
    StudioPrincipal actor = new StudioPrincipal(SpaceTestIds.nextId(), StudioRole.USER);
    Long scheduleId = SpaceTestIds.nextId();
    ScheduleDraftDTO draft = null;

    DomainException badCreateKey =
        assertThrows(DomainException.class, () -> controller.create(actor, "not-a-uuid", draft));
    DomainException badVersion =
        assertThrows(DomainException.class, () -> controller.delete(actor, scheduleId, "01"));
    DomainException badRunKey =
        assertThrows(DomainException.class, () -> controller.run(actor, scheduleId, "not-a-uuid"));

    assertEquals(DomainErrorCode.VALIDATION, badCreateKey.code());
    assertEquals(DomainErrorCode.VALIDATION, badVersion.code());
    assertEquals(DomainErrorCode.VALIDATION, badRunKey.code());
    assertEquals(
        "/api/schedules", ScheduleController.class.getAnnotation(RequestMapping.class).value()[0]);
    verifyNoInteractions(service);
  }
}
