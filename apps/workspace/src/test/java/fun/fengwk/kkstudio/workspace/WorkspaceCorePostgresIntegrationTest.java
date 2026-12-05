package fun.fengwk.kkstudio.workspace;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.any;
import static org.mockito.Mockito.eq;
import static org.mockito.Mockito.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import fun.fengwk.kkstudio.canvas.CanvasDocuments;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.api.AcceptCommandsCommand;
import fun.fengwk.kkstudio.harness.api.AcceptCommandsTarget.NewRootSession;
import fun.fengwk.kkstudio.harness.api.AcceptedCommands;
import fun.fengwk.kkstudio.harness.api.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.command.ThreadCommand;
import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.platform.account.StudioAccountService;
import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.account.StudioRole;
import fun.fengwk.kkstudio.platform.account.StudioUserLock;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessUserMessageContentDTO.TextDTO;
import fun.fengwk.kkstudio.platform.harness.store.HarnessPlacementQuery;
import fun.fengwk.kkstudio.platform.orchestration.HarnessCommandAcceptanceOrchestrator;
import fun.fengwk.kkstudio.platform.orchestration.IdleThreadOrchestrator;
import fun.fengwk.kkstudio.platform.orchestration.ResourceOwnership.Kind;
import fun.fengwk.kkstudio.platform.orchestration.SessionDeletionOrchestrator;
import fun.fengwk.kkstudio.platform.orchestration.SessionInitialSettings;
import fun.fengwk.kkstudio.workspace.dto.CanvasCreateDTO;
import fun.fengwk.kkstudio.workspace.dto.SessionCreateDTO;
import fun.fengwk.kkstudio.workspace.dto.WorkspaceResourceKind;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/** PostgreSQL-backed workspace service coverage with Harness and Canvas boundary fakes. */
@Testcontainers
class WorkspaceCorePostgresIntegrationTest {
  @Container
  private static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:17-alpine");

  @BeforeAll
  static void migrate() {
    Flyway.configure()
        .dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
        .load()
        .migrate();
  }

  @Test
  void treeBuildsFolderHierarchyAndLoadsPlacedCanvasFromPostgres() {
    var jdbc = jdbc();
    var owner = testUser(jdbc, "tree-owner");
    var spaces = workspaceService(jdbc);
    var space =
        createWorkspace(
            spaces,
            owner,
            UUID.randomUUID(),
            new WorkspaceService.Create("Tree", "Root", null, null, false));
    var folders = new FolderService(spaces, jdbc);
    var root =
        jdbc.sql("select id from workspace_folder where workspace_id = :space")
            .param("space", space.id())
            .query(UUID.class)
            .single();
    var child =
        folders.create(
            owner, space.id(), UUID.randomUUID(), new FolderService.Create(root, "Nested", 0));
    UUID canvas = UUID.randomUUID();
    jdbc.sql("insert into canvas_document (id, title) values (:id, 'Canvas title')")
        .param("id", canvas)
        .update();
    var placements = new WorkspacePlacements(jdbc);
    placements.insert(
        space.id(),
        child.id(),
        canvas,
        Kind.CANVAS,
        null,
        WorkspacePlacements.fingerprint("canvas"),
        1,
        null);
    var canvases = mock(CanvasDocuments.class);
    when(canvases.findTitles(List.of(canvas))).thenReturn(Map.of(canvas, "Canvas title"));
    var harness = mock(HarnessPlacementQuery.class);
    var tree =
        new WorkspaceTreeService(spaces, placements, harness, runtimeProvider(), canvases, jdbc);

    var result = tree.tree(owner, space.id());

    assertEquals("1", result.treeVersion());
    assertEquals("Root", result.folders().getFirst().name());
    var nested = result.folders().getFirst().children().getFirst();
    assertEquals(child.id(), nested.id());
    assertEquals(WorkspaceResourceKind.CANVAS, nested.resources().getFirst().kind());
    assertEquals(canvas, nested.resources().getFirst().id());
    assertEquals("Canvas title", nested.resources().getFirst().title());
    assertNull(nested.resources().getFirst().threads());
    verify(harness).sessions(List.of());
    verify(harness).threads(List.of());
  }

  @Test
  void createReplaysPersistedSessionAndReturnsOriginalCreationResult() {
    var jdbc = jdbc();
    var owner = testUser(jdbc, "session-replay-owner");
    var spaces = workspaceService(jdbc);
    var space =
        createWorkspace(
            spaces,
            owner,
            UUID.randomUUID(),
            new WorkspaceService.Create("Replay", "Root", null, null, false));
    UUID key = UUID.randomUUID();
    UUID actorScope = WorkspaceService.derivedId("actor-workspace", owner.userId(), space.id());
    UUID sessionId = WorkspaceService.derivedId("session", actorScope, key);
    UUID threadId = WorkspaceSessions.mainId(owner, space.id(), key);
    UUID commandId = UUID.randomUUID();
    String agent = "test-agent-" + UUID.randomUUID();
    jdbc.sql("insert into agent (name, config) values (:name, '{}'::jsonb)")
        .param("name", agent)
        .update();
    jdbc.sql(
            "insert into harness_session (id, name, created_at) "
                + "values (:id, 'Persisted', current_timestamp)")
        .param("id", sessionId)
        .update();
    var request =
        new SessionCreateDTO(null, null, List.of(new TextDTO("Initial prompt")), null, null, null);
    var placements = new WorkspacePlacements(jdbc);
    placements.insert(
        space.id(),
        placements.firstRootFolder(space.id()),
        sessionId,
        Kind.SESSION,
        agent,
        WorkspacePlacements.fingerprint(request),
        1,
        commandId);
    var acceptance = mock(HarnessCommandAcceptanceOrchestrator.class);
    var settings = mock(SessionInitialSettings.class);
    var service =
        new WorkspaceSessions(
            spaces,
            jdbc,
            placements,
            mock(HarnessPlacementQuery.class),
            mock(WorkspaceTreeService.class),
            runtimeProvider(),
            acceptance,
            mock(IdleThreadOrchestrator.class),
            mock(SessionDeletionOrchestrator.class),
            settings);

    var first = service.create(owner, space.id(), key, request);
    var replay = service.create(owner, space.id(), key, request);
    var reusedKeyError =
        assertThrows(
            DomainException.class,
            () ->
                service.create(
                    owner,
                    space.id(),
                    key,
                    new SessionCreateDTO(
                        null, null, List.of(new TextDTO("Different prompt")), null, null, null)));

    assertEquals(sessionId, first.sessionId());
    assertEquals(threadId, first.threadId());
    assertEquals(commandId, first.commandId());
    assertEquals("1", first.treeVersion());
    assertEquals(first, replay);
    assertEquals("IDEMPOTENCY_KEY_REUSED", reusedKeyError.reason());
    assertEquals(
        1L,
        jdbc.sql("select count(*) from workspace_resource where workspace_id = :space")
            .param("space", space.id())
            .query(Long.class)
            .single());
    verifyNoInteractions(acceptance, settings);
  }

  @Test
  void createRejectsEmptyMessageAfterResolvingRealSpaceAndFolder() {
    var jdbc = jdbc();
    var owner = testUser(jdbc, "session-owner");
    var spaces = workspaceService(jdbc);
    var space =
        createWorkspace(
            spaces,
            owner,
            UUID.randomUUID(),
            new WorkspaceService.Create("Sessions", "Root", null, null, false));
    var acceptance = mock(HarnessCommandAcceptanceOrchestrator.class);
    var service =
        new WorkspaceSessions(
            spaces,
            jdbc,
            new WorkspacePlacements(jdbc),
            mock(HarnessPlacementQuery.class),
            mock(WorkspaceTreeService.class),
            runtimeProvider(),
            acceptance,
            mock(IdleThreadOrchestrator.class),
            mock(SessionDeletionOrchestrator.class),
            mock(SessionInitialSettings.class));

    var error =
        assertThrows(
            DomainException.class,
            () ->
                service.create(
                    owner,
                    space.id(),
                    UUID.randomUUID(),
                    new SessionCreateDTO(null, null, List.of(), null, null, null)));

    assertEquals("INVALID_ARGUMENT", error.reason());
    verifyNoInteractions(acceptance);
    assertEquals(
        0L,
        jdbc.sql("select count(*) from workspace_resource where workspace_id = :space")
            .param("space", space.id())
            .query(Long.class)
            .single());
  }

  /** Members can independently create with the same key, keeping their Agent selections. */
  @Test
  void sameKeyIsActorScopedForSessionAndCanvasAndAgentOverrideIsHonored() {
    var jdbc = jdbc();
    var owner = testUser(jdbc, "cross-actor-owner");
    var member = testMember(jdbc, "cross-actor-member");
    var spaces = workspaceService(jdbc);
    String defaultAgent = UUID.randomUUID().toString();
    String explicitAgent = UUID.randomUUID().toString();
    jdbc.sql("insert into agent (name, config) values (:name, '{}'::jsonb)")
        .param("name", defaultAgent)
        .update();
    jdbc.sql("insert into agent (name, config) values (:name, '{}'::jsonb)")
        .param("name", explicitAgent)
        .update();
    var space =
        createWorkspace(
            spaces,
            owner,
            UUID.randomUUID(),
            new WorkspaceService.Create("Actors", "Root", defaultAgent, null, false));
    spaces.addMember(owner, space.id(), member.userId());
    UUID folder = new WorkspacePlacements(jdbc).firstRootFolder(space.id());
    var canvases = mock(CanvasDocuments.class);
    when(canvases.create(any(), any()))
        .thenAnswer(
            invocation -> {
              jdbc.sql("insert into canvas_document (id, title) values (:id, :title)")
                  .param("id", invocation.getArgument(0, UUID.class))
                  .param("title", invocation.getArgument(1, String.class))
                  .update();
              return null;
            });
    var resources =
        new WorkspaceResources(
            spaces,
            new WorkspacePlacements(jdbc),
            canvases,
            runtimeProvider(),
            mock(HarnessPlacementQuery.class));
    UUID key = UUID.randomUUID();
    var ownerCanvasRequest = new CanvasCreateDTO(folder, "Owner", "0");
    var ownerCanvas = resources.createCanvas(owner, space.id(), key, ownerCanvasRequest);
    var memberCanvas =
        resources.createCanvas(member, space.id(), key, new CanvasCreateDTO(folder, "Member", "1"));

    var settings = mock(SessionInitialSettings.class);
    var defaultBranch = mock(BranchSettings.class);
    var explicitBranch = mock(BranchSettings.class);
    when(defaultBranch.agentName()).thenReturn(defaultAgent);
    when(explicitBranch.agentName()).thenReturn(explicitAgent);
    when(settings.resolveBuiltin(eq(UUID.fromString(defaultAgent)), eq(owner.userId()), isNull()))
        .thenReturn(agentSnapshot(defaultAgent, owner.userId(), defaultBranch));
    when(settings.resolveBuiltin(eq(UUID.fromString(explicitAgent)), eq(member.userId()), isNull()))
        .thenReturn(agentSnapshot(explicitAgent, member.userId(), explicitBranch));
    var acceptance = mock(HarnessCommandAcceptanceOrchestrator.class);
    when(acceptance.createSession(any(), any()))
        .thenAnswer(
            invocation -> {
              var command = invocation.getArgument(1, AcceptCommandsCommand.class);
              var target = (NewRootSession) command.target();
              jdbc.sql(
                      "insert into harness_session (id, name, created_at) values (:id, 'Created', current_timestamp)")
                  .param("id", target.sessionId())
                  .update();
              return accepted(command.commands().getFirst().idempotencyKey());
            });
    var sessions = sessionService(spaces, jdbc, acceptance, settings);
    var ownerSession =
        sessions.create(
            owner,
            space.id(),
            key,
            new SessionCreateDTO(null, null, List.of(new TextDTO("Owner")), null, null, null));
    var memberSession =
        sessions.create(
            member,
            space.id(),
            key,
            new SessionCreateDTO(
                null, explicitAgent, List.of(new TextDTO("Member")), null, null, null));

    assertNotEquals(ownerCanvas.id(), memberCanvas.id());
    assertEquals(ownerCanvas, resources.createCanvas(owner, space.id(), key, ownerCanvasRequest));
    assertNotEquals(ownerSession.sessionId(), memberSession.sessionId());
    assertNotEquals(ownerSession.threadId(), memberSession.threadId());
    assertEquals(
        defaultAgent,
        jdbc.sql("select agent_name from workspace_resource where id=:id")
            .param("id", ownerSession.sessionId())
            .query(String.class)
            .single());
    assertEquals(
        explicitAgent,
        jdbc.sql("select agent_name from workspace_resource where id=:id")
            .param("id", memberSession.sessionId())
            .query(String.class)
            .single());
    verify(settings).resolveBuiltin(UUID.fromString(defaultAgent), owner.userId(), null);
    verify(settings).resolveBuiltin(UUID.fromString(explicitAgent), member.userId(), null);
  }

  private static TurnIdentity.AgentSnapshot agentSnapshot(
      String agentName, UUID ownerId, BranchSettings settings) {
    return new TurnIdentity.AgentSnapshot(
        UUID.fromString(agentName), ownerId, "v1", "builtin", settings, "{}");
  }

  private static JdbcClient jdbc() {
    var dataSource =
        new DriverManagerDataSource(
            POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
    return JdbcClient.create(dataSource);
  }

  private static StudioPrincipal testUser(JdbcClient jdbc, String username) {
    UUID id = UUID.randomUUID();
    jdbc.sql(
            """
            insert into studio_user (id, username, role, password_hash)
            values (:id, :username, 'ADMIN', '{noop}workspace-test-password')
            """)
        .param("id", id)
        .param("username", username)
        .update();
    return new StudioPrincipal(id, username, StudioRole.ADMIN);
  }

  private static WorkspaceService workspaceService(JdbcClient jdbc) {
    return new WorkspaceService(
        jdbc,
        new StudioUserLock(jdbc),
        mock(StudioAccountService.class),
        mock(WorkspaceScheduleSuspension.class));
  }

  private static WorkspaceService.Space createWorkspace(
      WorkspaceService spaces, StudioPrincipal actor, UUID key, WorkspaceService.Create request) {
    var space = spaces.create(actor, key, request);
    spaces.addMember(actor, space.id(), actor.userId());
    return space;
  }

  private static WorkspaceSessions sessionService(
      WorkspaceService spaces,
      JdbcClient jdbc,
      HarnessCommandAcceptanceOrchestrator acceptance,
      SessionInitialSettings settings) {
    return new WorkspaceSessions(
        spaces,
        jdbc,
        new WorkspacePlacements(jdbc),
        mock(HarnessPlacementQuery.class),
        mock(WorkspaceTreeService.class),
        runtimeProvider(),
        acceptance,
        mock(IdleThreadOrchestrator.class),
        mock(SessionDeletionOrchestrator.class),
        settings);
  }

  private static AcceptedCommands accepted(UUID idempotencyKey) {
    var accepted = mock(AcceptedCommands.class);
    var command = mock(ThreadCommand.class);
    when(accepted.acceptedCommands()).thenReturn(List.of(command));
    when(command.idempotencyKey()).thenReturn(idempotencyKey);
    return accepted;
  }

  private static StudioPrincipal testMember(JdbcClient jdbc, String username) {
    UUID id = UUID.randomUUID();
    jdbc.sql(
            """
            insert into studio_user (id, username, role, password_hash)
            values (:id, :username, 'USER', '{noop}workspace-test-password')
            """)
        .param("id", id)
        .param("username", username)
        .update();
    return new StudioPrincipal(id, username, StudioRole.USER);
  }

  private static ObjectProvider<HarnessRuntime> runtimeProvider() {
    return new StaticListableBeanFactory().getBeanProvider(HarnessRuntime.class);
  }
}
