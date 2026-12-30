package fun.fengwk.kkstudio.chatspace.http;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import tools.jackson.databind.ObjectMapper;

import fun.fengwk.kkstudio.chatspace.ChatSpaceTestIds;
import fun.fengwk.kkstudio.chatspace.ChatSpaceWorkspaces;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceThreadWorkspaceDTO;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceWorkspaceCapabilityDTO;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceWorkspaceCheckpointDTO;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceWorkspaceRebuildDTO;
import fun.fengwk.kkstudio.common.error.DomainErrorCode;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.account.role.StudioRole;
import fun.fengwk.kkstudio.platform.harness.access.WorkspaceMode;

import java.lang.annotation.Annotation;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

class ChatSpaceWorkspaceControllerTest {
  private final ChatSpaceWorkspaces service = mock(ChatSpaceWorkspaces.class);
  private final ChatSpaceWorkspaceController controller = new ChatSpaceWorkspaceController(service);
  private final StudioPrincipal actor =
      new StudioPrincipal(ChatSpaceTestIds.nextId(), StudioRole.USER);
  private final Long space = ChatSpaceTestIds.nextId();
  private final UUID token = UUID.randomUUID();
  private final Long thread = ChatSpaceTestIds.nextId();
  private final ChatSpaceThreadWorkspaceDTO status =
      new ChatSpaceThreadWorkspaceDTO(WorkspaceMode.MANAGED, "/m", "sha", null, false);

  @Test
  void rebuildRequiresCanonicalConfirmationToken() throws Exception {
    when(service.rebuild(actor.userId(), space, thread, token)).thenReturn(status);
    ObjectMapper json = new ObjectMapper();

    // Missing body, JSON null, empty object and invalid confirmation must all be rejected.
    List<ChatSpaceWorkspaceRebuildDTO> rejectedBodies =
        Arrays.asList(
            json.readValue("null", ChatSpaceWorkspaceRebuildDTO.class),
            json.readValue("{}", ChatSpaceWorkspaceRebuildDTO.class),
            json.readValue("{\"confirmation\":\"invalid\"}", ChatSpaceWorkspaceRebuildDTO.class));
    assertEquals(3, rejectedBodies.size());
    for (ChatSpaceWorkspaceRebuildDTO body : rejectedBodies) {
      DomainException failure =
          assertThrows(DomainException.class, () -> controller.rebuild(actor, space, thread, body));
      assertEquals(DomainErrorCode.VALIDATION, failure.code());
    }
    DomainException missing =
        assertThrows(DomainException.class, () -> controller.rebuild(actor, space, thread, null));
    assertEquals(DomainErrorCode.VALIDATION, missing.code());
    verifyNoInteractions(service);

    ChatSpaceWorkspaceRebuildDTO parsed =
        json.readValue("{\"confirmation\":\"" + token + "\"}", ChatSpaceWorkspaceRebuildDTO.class);
    assertEquals(token.toString(), parsed.confirmation());
    assertEquals(status, controller.rebuild(actor, space, thread, parsed));
    verify(service, times(1)).rebuild(actor.userId(), space, thread, token);
  }

  @Test
  void routesMatchWorkspaceContract() {
    Long entry = ChatSpaceTestIds.nextId();
    Long env = ChatSpaceTestIds.nextId();
    when(service.capability(actor.userId(), space, env))
        .thenReturn(new ChatSpaceWorkspaceCapabilityDTO(true));
    when(service.workspace(actor.userId(), space, thread)).thenReturn(status);
    when(service.checkpoint(actor.userId(), space, thread, entry))
        .thenReturn(new ChatSpaceWorkspaceCheckpointDTO("sha", null));
    when(service.rebuild(actor.userId(), space, thread, token)).thenReturn(status);

    assertEquals(true, controller.capability(actor, space, env).available());
    assertEquals(status, controller.workspace(actor, space, thread));
    assertEquals("sha", controller.checkpoint(actor, space, thread, entry).commit());
    assertEquals(
        status,
        controller.rebuild(
            actor, space, thread, new ChatSpaceWorkspaceRebuildDTO(token.toString())));

    assertEquals(
        List.of(
            "/api/chat-spaces/{spaceId}/environments/{environmentId}/workspace-capability",
            "/api/chat-spaces/{spaceId}/threads/{threadId}/workspace",
            "/api/chat-spaces/{spaceId}/threads/{threadId}/workspace/checkpoints/{turnEndEntryId}"),
        mappingPaths(GetMapping.class));
    assertEquals(
        List.of(
            "/api/chat-spaces/{spaceId}/threads/{threadId}/workspace/rebuild",
            "/api/chat-spaces/{spaceId}/threads/{threadId}/workspace/rebuild-confirmation"),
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
