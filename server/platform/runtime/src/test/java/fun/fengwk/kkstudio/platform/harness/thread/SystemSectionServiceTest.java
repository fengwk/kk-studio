package fun.fengwk.kkstudio.platform.harness.thread;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.api.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.history.*;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.platform.account.*;
import fun.fengwk.kkstudio.platform.account.dto.StudioRole;
import fun.fengwk.kkstudio.platform.harness.store.HarnessSystemSectionQuery;
import fun.fengwk.kkstudio.platform.harness.task.SystemSection;
import fun.fengwk.kkstudio.platform.orchestration.HarnessVisibility;
import fun.fengwk.kkstudio.platformtest.harness.HarnessRuntimeTestFixtures;

import java.util.*;

class SystemSectionServiceTest {
  private final HarnessRuntime runtime = mock(HarnessRuntime.class);
  private final HarnessVisibility visibility = mock(HarnessVisibility.class);
  private final HarnessSystemSectionQuery query = mock(HarnessSystemSectionQuery.class);
  private final SystemSectionService service = new SystemSectionService(runtime, visibility, query);
  private final UUID actor = UUID.randomUUID(),
      agentOwner = UUID.randomUUID(),
      envOwner = UUID.randomUUID();

  @Test
  void authorizesEverySectionByFrozenSourceNotMembershipOrCurrentAssets() {
    var root = HarnessRuntimeTestFixtures.rootEntry();
    var identity = mock(TurnIdentity.class);
    var agent = mock(TurnIdentity.AgentSnapshot.class);
    when(identity.actorId()).thenReturn(actor);
    when(identity.agent()).thenReturn(agent);
    when(agent.ownerId()).thenReturn(agentOwner);
    when(identity.authorizationSource())
        .thenReturn("{\"environment\":{\"ownerId\":\"" + envOwner + "\"}}");
    for (boolean baseline : List.of(true, false)) {
      for (var section : SystemSection.values()) {
        var entry =
            new Entry(
                UUID.randomUUID(),
                root.sessionId(),
                root.id(),
                new SystemPayload(
                    Map.of(section.key(), "saved text"), List.of(), List.of(), baseline),
                root.createdAt());
        when(runtime.getSessionEntryPath(root.sessionId(), entry.id()))
            .thenReturn(new EntryPath(List.of(root, entry)));
        when(query.identity(root.sessionId(), entry.id())).thenReturn(identity);
        UUID owner =
            switch (section.owner()) {
              case ACTOR -> actor;
              case AGENT -> agentOwner;
              case ENVIRONMENT -> envOwner;
            };
        for (UUID viewer : List.of(actor, agentOwner, envOwner, UUID.randomUUID())) {
          var principal = new StudioPrincipal(viewer, "viewer", StudioRole.USER);
          if (owner.equals(viewer)) {
            assertEquals(
                "saved text",
                service.read(principal, root.sessionId(), entry.id(), section.key()).text());
          } else {
            assertEquals(
                "SYSTEM_SECTION_PRIVATE",
                assertThrows(
                        DomainException.class,
                        () -> service.read(principal, root.sessionId(), entry.id(), section.key()))
                    .reason());
          }
        }
      }
    }
    assertNull(SystemSectionService.owner(null, identity));
    assertNull(SystemSectionService.owner(SystemSection.ROLE, null));
    when(identity.authorizationSource()).thenReturn("{}");
    assertNull(SystemSectionService.owner(SystemSection.SKILLS, identity));
    when(identity.authorizationSource())
        .thenReturn(
            "{\"delegations\":[],\"rootAuthorization\":\"{\\\"environment\\\":{\\\"ownerId\\\":\\\""
                + envOwner
                + "\\\"}}\"}");
    assertEquals(envOwner, SystemSectionService.owner(SystemSection.HOST_RULES, identity));
  }

  @Test
  void absentWrongTypeAndMissingProvenanceFailClosed() {
    var root = HarnessRuntimeTestFixtures.rootEntry();
    var viewer = new StudioPrincipal(actor, "actor", StudioRole.USER);
    when(runtime.getSessionEntryPath(root.sessionId(), root.id()))
        .thenReturn(new EntryPath(List.of(root)));
    assertThrows(
        DomainException.class, () -> service.read(viewer, root.sessionId(), root.id(), "platform"));
    var entry =
        new Entry(
            UUID.randomUUID(),
            root.sessionId(),
            root.id(),
            new SystemPayload(
                Map.of("platform", "text", "unknown", "private"), List.of(), List.of(), true),
            root.createdAt());
    when(runtime.getSessionEntryPath(root.sessionId(), entry.id()))
        .thenReturn(new EntryPath(List.of(root, entry)));
    assertThrows(
        DomainException.class, () -> service.read(viewer, root.sessionId(), entry.id(), "absent"));
    assertEquals(
        "SYSTEM_SECTION_PRIVATE",
        assertThrows(
                DomainException.class,
                () -> service.read(viewer, root.sessionId(), entry.id(), "platform"))
            .reason());
    assertEquals(
        "SYSTEM_SECTION_PRIVATE",
        assertThrows(
                DomainException.class,
                () -> service.read(viewer, root.sessionId(), entry.id(), "unknown"))
            .reason());
  }

  @Test
  void nonMemberIsRejectedBeforeAnyEntryOrIdentityRead() {
    var principal = new StudioPrincipal(actor, "actor", StudioRole.USER);
    UUID session = UUID.randomUUID();
    doThrow(HarnessVisibility.notFound()).when(visibility).requireSession(principal, session);
    assertThrows(
        DomainException.class,
        () -> service.read(principal, session, UUID.randomUUID(), "platform"));
    verifyNoInteractions(runtime, query);
  }
}
