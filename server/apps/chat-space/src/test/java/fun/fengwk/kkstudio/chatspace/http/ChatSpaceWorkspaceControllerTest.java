package fun.fengwk.kkstudio.chatspace.http;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;

import fun.fengwk.kkstudio.chatspace.ChatSpaceWorkspaces;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceThreadWorkspaceDTO;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceWorkspaceCapabilityDTO;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceWorkspaceCheckpointDTO;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceWorkspaceRebuildDTO;
import fun.fengwk.kkstudio.common.error.DomainErrorCode;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.account.dto.StudioRole;
import fun.fengwk.kkstudio.platform.harness.access.WorkspaceMode;

import java.lang.annotation.Annotation;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

class ChatSpaceWorkspaceControllerTest {
  @Test
  void routesAndExplicitRebuildConfirmationMatchContract() {
    ChatSpaceWorkspaces service = mock(ChatSpaceWorkspaces.class);
    ChatSpaceWorkspaceController controller = new ChatSpaceWorkspaceController(service);
    StudioPrincipal actor = new StudioPrincipal(UUID.randomUUID(), StudioRole.USER);
    UUID space = UUID.randomUUID();
    UUID thread = UUID.randomUUID();
    UUID entry = UUID.randomUUID();
    UUID env = UUID.randomUUID();
    ChatSpaceThreadWorkspaceDTO status =
        new ChatSpaceThreadWorkspaceDTO(WorkspaceMode.MANAGED, "/m", "sha", null);
    when(service.rebuild(actor.userId(), space, thread)).thenReturn(status);
    when(service.capability(actor.userId(), space, env))
        .thenReturn(new ChatSpaceWorkspaceCapabilityDTO(true));
    when(service.workspace(actor.userId(), space, thread)).thenReturn(status);
    when(service.checkpoint(actor.userId(), space, thread, entry))
        .thenReturn(new ChatSpaceWorkspaceCheckpointDTO("sha", null));

    assertEquals(status, controller.rebuild(actor, space, thread, null));
    assertEquals(
        status, controller.rebuild(actor, space, thread, new ChatSpaceWorkspaceRebuildDTO(true)));
    assertEquals(true, controller.capability(actor, space, env).available());
    assertEquals(status, controller.workspace(actor, space, thread));
    assertEquals("sha", controller.checkpoint(actor, space, thread, entry).commit());

    DomainException rejected =
        assertThrows(
            DomainException.class,
            () -> controller.rebuild(actor, space, thread, new ChatSpaceWorkspaceRebuildDTO(false)));
    assertEquals(DomainErrorCode.VALIDATION, rejected.code());
    verify(service, times(2)).rebuild(actor.userId(), space, thread);

    assertEquals(
        List.of(
            "/api/chat-spaces/{spaceId}/environments/{environmentId}/workspace-capability",
            "/api/chat-spaces/{spaceId}/threads/{threadId}/workspace",
            "/api/chat-spaces/{spaceId}/threads/{threadId}/workspace/checkpoints/{turnEndEntryId}"),
        mappingPaths(GetMapping.class));
    assertEquals(
        List.of("/api/chat-spaces/{spaceId}/threads/{threadId}/workspace/rebuild"),
        mappingPaths(PostMapping.class));
    assertNull(ChatSpaceWorkspaceController.class.getAnnotation(RequestMapping.class));
  }

  private static List<String> mappingPaths(Class<? extends Annotation> type) {
    return Arrays.stream(ChatSpaceWorkspaceController.class.getDeclaredMethods())
        .filter(method -> method.isAnnotationPresent(type))
        .map(
            method -> {
              if (method.isAnnotationPresent(GetMapping.class)) {
                return method.getAnnotation(GetMapping.class).value()[0];
              }
              return method.getAnnotation(PostMapping.class).value()[0];
            })
        .sorted()
        .toList();
  }
}
