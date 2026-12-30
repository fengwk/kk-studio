package fun.fengwk.kkstudio.studio.http;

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

import fun.fengwk.kkstudio.common.error.DomainErrorCode;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.account.role.StudioRole;
import fun.fengwk.kkstudio.platform.harness.access.WorkspaceMode;
import fun.fengwk.kkstudio.studio.SpaceTestIds;
import fun.fengwk.kkstudio.studio.SpaceWorkspaces;
import fun.fengwk.kkstudio.studio.dto.SpaceThreadWorkspaceDTO;
import fun.fengwk.kkstudio.studio.dto.SpaceWorkspaceCapabilityDTO;
import fun.fengwk.kkstudio.studio.dto.SpaceWorkspaceCheckpointDTO;
import fun.fengwk.kkstudio.studio.dto.SpaceWorkspaceRebuildDTO;

import java.lang.annotation.Annotation;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

class SpaceWorkspaceControllerTest {
  private final SpaceWorkspaces service = mock(SpaceWorkspaces.class);
  private final SpaceWorkspaceController controller = new SpaceWorkspaceController(service);
  private final StudioPrincipal actor = new StudioPrincipal(SpaceTestIds.nextId(), StudioRole.USER);
  private final Long space = SpaceTestIds.nextId();
  private final UUID token = UUID.randomUUID();
  private final Long thread = SpaceTestIds.nextId();
  private final SpaceThreadWorkspaceDTO status =
      new SpaceThreadWorkspaceDTO(WorkspaceMode.MANAGED, "/m", "sha", null, false);

  @Test
  void rebuildRequiresCanonicalConfirmationToken() throws Exception {
    when(service.rebuild(actor.userId(), space, thread, token)).thenReturn(status);
    ObjectMapper json = new ObjectMapper();

    // Missing body, JSON null, empty object and invalid confirmation must all be rejected.
    List<SpaceWorkspaceRebuildDTO> rejectedBodies =
        Arrays.asList(
            json.readValue("null", SpaceWorkspaceRebuildDTO.class),
            json.readValue("{}", SpaceWorkspaceRebuildDTO.class),
            json.readValue("{\"confirmation\":\"invalid\"}", SpaceWorkspaceRebuildDTO.class));
    assertEquals(3, rejectedBodies.size());
    for (SpaceWorkspaceRebuildDTO body : rejectedBodies) {
      DomainException failure =
          assertThrows(DomainException.class, () -> controller.rebuild(actor, space, thread, body));
      assertEquals(DomainErrorCode.VALIDATION, failure.code());
    }
    DomainException missing =
        assertThrows(DomainException.class, () -> controller.rebuild(actor, space, thread, null));
    assertEquals(DomainErrorCode.VALIDATION, missing.code());
    verifyNoInteractions(service);

    SpaceWorkspaceRebuildDTO parsed =
        json.readValue("{\"confirmation\":\"" + token + "\"}", SpaceWorkspaceRebuildDTO.class);
    assertEquals(token.toString(), parsed.confirmation());
    assertEquals(status, controller.rebuild(actor, space, thread, parsed));
    verify(service, times(1)).rebuild(actor.userId(), space, thread, token);
  }

  @Test
  void routesMatchWorkspaceContract() {
    Long entry = SpaceTestIds.nextId();
    Long env = SpaceTestIds.nextId();
    when(service.capability(actor.userId(), space, env))
        .thenReturn(new SpaceWorkspaceCapabilityDTO(true));
    when(service.workspace(actor.userId(), space, thread)).thenReturn(status);
    when(service.checkpoint(actor.userId(), space, thread, entry))
        .thenReturn(new SpaceWorkspaceCheckpointDTO("sha", null));
    when(service.rebuild(actor.userId(), space, thread, token)).thenReturn(status);

    assertEquals(true, controller.capability(actor, space, env).available());
    assertEquals(status, controller.workspace(actor, space, thread));
    assertEquals("sha", controller.checkpoint(actor, space, thread, entry).commit());
    assertEquals(
        status,
        controller.rebuild(actor, space, thread, new SpaceWorkspaceRebuildDTO(token.toString())));

    assertEquals(
        List.of(
            "/api/spaces/{spaceId}/environments/{environmentId}/workspace-capability",
            "/api/spaces/{spaceId}/threads/{threadId}/workspace",
            "/api/spaces/{spaceId}/threads/{threadId}/workspace/checkpoints/{turnEndEntryId}"),
        mappingPaths(GetMapping.class));
    assertEquals(
        List.of(
            "/api/spaces/{spaceId}/threads/{threadId}/workspace/rebuild",
            "/api/spaces/{spaceId}/threads/{threadId}/workspace/rebuild-confirmation"),
        mappingPaths(PostMapping.class));
    assertNull(SpaceWorkspaceController.class.getAnnotation(RequestMapping.class));
  }

  private static List<String> mappingPaths(Class<? extends Annotation> type) {
    return Arrays.stream(SpaceWorkspaceController.class.getDeclaredMethods())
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
