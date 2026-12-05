package fun.fengwk.kkstudio.workspace;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.postgresql.PGConnection;
import org.postgresql.PGNotification;
import org.postgresql.util.PSQLException;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.FilterType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.json.JsonMapper;

import fun.fengwk.kkstudio.common.error.DomainErrorCode;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.notification.NotificationBus;
import fun.fengwk.kkstudio.platform.account.StudioAccountService;
import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.account.StudioRole;
import fun.fengwk.kkstudio.platform.account.StudioUserLock;
import fun.fengwk.kkstudio.platform.harness.store.HarnessPlacementQuery;
import fun.fengwk.kkstudio.platform.orchestration.ResourceAccess;
import fun.fengwk.kkstudio.platform.orchestration.ResourceOwnership;
import fun.fengwk.kkstudio.platform.orchestration.ResourceOwnership.Kind;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

@Testcontainers
class WorkspacePostgresIntegrationTest {
  @Container
  private static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:17-alpine");

  @BeforeAll
  static void migrate() {
    Flyway.configure()
        .dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
        .load()
        .migrate();
  }

  /** Independent archive requests no longer enforce a per-user active workspace. */
  @Test
  void concurrentArchiveAllowsNoActiveWorkspace() throws Exception {
    try (var context = serviceContext();
        var executor = Executors.newFixedThreadPool(2)) {
      var service = context.getBean(WorkspaceService.class);
      var owner = testUser(context, "archive-owner");
      var first = create(service, owner, "Concurrent first");
      var second = create(service, owner, "Concurrent second");
      var barrier = new CyclicBarrier(2);
      var a = executor.submit(() -> archive(service, owner, first.id(), barrier));
      var b = executor.submit(() -> archive(service, owner, second.id(), barrier));
      assertTrue(a.get(10, TimeUnit.SECONDS));
      assertTrue(b.get(10, TimeUnit.SECONDS));
      assertEquals(
          0, service.list(owner).stream().filter(space -> space.archivedAt() == null).count());
    }
  }

  /**
   * Mutating a space changes only the config version and cannot alter the stored creation result.
   */
  @Test
  void adminPatchChecksVersionAndCreateReplaysOriginal() {
    try (var context = serviceContext()) {
      var service = context.getBean(WorkspaceService.class);
      var owner = testUser(context, "replay-owner");
      var outsider = testMember(context, "replay-outsider");
      var key = UUID.randomUUID();
      var request = new WorkspaceService.Create("Original", "Root", null, null, false);
      var space = service.create(owner, key, request);
      service.addMember(owner, space.id(), owner.userId());
      var rename = new WorkspaceService.Patch(0, "Renamed", null, null, null, null);
      assertEquals(
          DomainErrorCode.FORBIDDEN,
          assertThrows(DomainException.class, () -> service.patch(outsider, space.id(), rename))
              .code());
      assertEquals(0, service.list(outsider).size());
      var renamed = service.patch(owner, space.id(), rename);
      assertEquals(1, renamed.version());
      assertEquals(space.treeVersion(), renamed.treeVersion());
      assertEquals(
          DomainErrorCode.VERSION_CONFLICT,
          assertThrows(DomainException.class, () -> service.patch(owner, space.id(), rename))
              .code());
      assertEquals(space, service.create(owner, key, request));
      assertEquals(
          "IDEMPOTENCY_KEY_REUSED",
          assertThrows(
                  DomainException.class,
                  () ->
                      service.create(
                          owner,
                          key,
                          new WorkspaceService.Create("Different", "Root", null, null, false)))
              .reason());
      assertEquals("Renamed", service.list(owner).getFirst().title());
    }
  }

  /** Cycle and stale moves leave both sequences unchanged; a valid move compacts both sides. */
  @Test
  void folderMoveChecksTopologyAndVersionBeforeReordering() {
    try (var context = serviceContext()) {
      var spaces = context.getBean(WorkspaceService.class);
      var folders = context.getBean(FolderService.class);
      var owner = testUser(context, "folder-owner");
      var space = create(spaces, owner, "Folders").id();
      var jdbc = context.getBean(JdbcClient.class);
      var root =
          jdbc.sql("select id from workspace_folder where workspace_id = :space")
              .param("space", space)
              .query(UUID.class)
              .single();
      var key = UUID.randomUUID();
      var createChild = new FolderService.Create(root, "Child", 0);
      var child = folders.create(owner, space, key, createChild);
      var sibling =
          folders.create(
              owner, space, UUID.randomUUID(), new FolderService.Create(root, "Sibling", 1));
      var otherRoot =
          folders.create(
              owner, space, UUID.randomUUID(), new FolderService.Create(null, "Other", 2));
      assertEquals(4, folders.rename(owner, space, child.id(), "Renamed"));
      assertEquals(4, folders.rename(owner, space, child.id(), "Renamed"));
      assertEquals(child, folders.create(owner, space, key, createChild));
      assertEquals(
          "IDEMPOTENCY_KEY_REUSED",
          assertThrows(
                  DomainException.class,
                  () ->
                      folders.create(
                          owner, space, key, new FolderService.Create(root, "Different", 0)))
              .reason());
      assertEquals(
          "INVALID_FOLDER",
          assertThrows(
                  DomainException.class,
                  () -> folders.move(owner, space, root, child.id(), null, 4))
              .reason());
      assertEquals(
          DomainErrorCode.VERSION_CONFLICT,
          assertThrows(
                  DomainException.class,
                  () -> folders.move(owner, space, child.id(), otherRoot.id(), null, 2))
              .code());
      assertEquals(5, folders.move(owner, space, child.id(), otherRoot.id(), null, 4));
      assertEquals(
          0,
          jdbc.sql("select position from workspace_folder where id = :id")
              .param("id", sibling.id())
              .query(Integer.class)
              .single());
      assertEquals(
          otherRoot.id(),
          jdbc.sql("select parent_id from workspace_folder where id = :id")
              .param("id", child.id())
              .query(UUID.class)
              .single());
      assertEquals(
          "FOLDER_NOT_EMPTY",
          assertThrows(DomainException.class, () -> folders.delete(owner, space, root, 5))
              .reason());
      assertEquals(6, folders.delete(owner, space, sibling.id(), 5));
      assertEquals(7, folders.delete(owner, space, root, 6));
      assertEquals(8, folders.delete(owner, space, child.id(), 7));
      assertEquals(
          "LAST_ROOT_FOLDER",
          assertThrows(DomainException.class, () -> folders.delete(owner, space, otherRoot.id(), 8))
              .reason());
    }
  }

  /** Batch placement lookup retains archived scope and evaluates membership per caller. */
  @Test
  void batchPlacementPreservesWorkspaceAndResourceKind() {
    try (var context = serviceContext()) {
      var spaces = context.getBean(WorkspaceService.class);
      var ownership = context.getBean(ResourceOwnership.class);
      var jdbc = context.getBean(JdbcClient.class);
      var first = testUser(context, "first-canvas-owner");
      var second = testUser(context, "second-canvas-owner");
      var archivedSpace = create(spaces, first, "Archived");
      create(spaces, first, "Active");
      spaces.patch(
          first, archivedSpace.id(), new WorkspaceService.Patch(0, null, true, null, null, null));
      var otherSpace = create(spaces, second, "Other");
      UUID a = placeCanvas(jdbc, archivedSpace.id());
      UUID b = placeCanvas(jdbc, otherSpace.id());
      var ids = List.of(a, b, a, UUID.randomUUID());

      assertEquals(
          Map.of(
              a, new ResourceOwnership.Placement(archivedSpace.id(), "Archived", true),
              b, new ResourceOwnership.Placement(otherSpace.id(), "Other", false)),
          ownership.findPlacements(ResourceOwnership.Kind.CANVAS, ids, first.userId()));
      assertEquals(
          Map.of(
              a, new ResourceOwnership.Placement(archivedSpace.id(), "Archived", false),
              b, new ResourceOwnership.Placement(otherSpace.id(), "Other", true)),
          ownership.findPlacements(ResourceOwnership.Kind.CANVAS, ids, second.userId()));
      assertEquals(
          Map.of(
              a, new ResourceOwnership.Placement(archivedSpace.id(), "Archived", false),
              b, new ResourceOwnership.Placement(otherSpace.id(), "Other", false)),
          ownership.findPlacements(ResourceOwnership.Kind.CANVAS, ids, null));
      assertEquals(
          Map.of(),
          ownership.findPlacements(ResourceOwnership.Kind.SESSION, List.of(a, b), first.userId()));
    }
  }

  /** Canvas writes require current membership and lock only the account and membership rows. */
  @Test
  void canvasWriteLockRequiresMembershipAndLocksOnlyAdmissionRows() throws SQLException {
    try (var context = serviceContext();
        var observer =
            DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())) {
      var spaces = context.getBean(WorkspaceService.class);
      var access = context.getBean(ResourceAccess.class);
      var admin = testUser(context, "resource-access-admin");
      var member = testMember(context, "resource-access-member");
      var workspace =
          spaces.create(
              admin,
              UUID.randomUUID(),
              new WorkspaceService.Create("Resource access", "Root", null, null, false));
      spaces.addMember(admin, workspace.id(), member.userId());
      UUID canvas = placeCanvas(context.getBean(JdbcClient.class), workspace.id());
      var transactions = new TransactionTemplate(context.getBean(JdbcTransactionManager.class));

      assertThrows(
          IllegalTransactionStateException.class, () -> access.lock(member, Kind.CANVAS, canvas));
      assertEquals(
          "RESOURCE_NOT_FOUND",
          assertThrows(
                  DomainException.class,
                  () ->
                      transactions.executeWithoutResult(
                          status -> access.lock(admin, Kind.CANVAS, canvas)))
              .reason());

      transactions.executeWithoutResult(
          status -> {
            access.lock(member, Kind.CANVAS, canvas);
            try {
              assertNowaitBlocked(
                  observer,
                  "select id from studio_user where id = ? for update nowait",
                  member.userId());
              assertNowaitBlocked(
                  observer,
                  "select user_id from workspace_member "
                      + "where workspace_id = ? and user_id = ? for update nowait",
                  workspace.id(),
                  member.userId());
              try (var statement =
                  observer.prepareStatement(
                      "select id from workspace where id = ? for update nowait")) {
                statement.setObject(1, workspace.id());
                try (var result = statement.executeQuery()) {
                  assertTrue(result.next());
                }
              }
            } catch (SQLException e) {
              throw new AssertionError(e);
            }
          });

      spaces.removeMember(admin, workspace.id(), member.userId());
      assertEquals(
          "RESOURCE_NOT_FOUND",
          assertThrows(
                  DomainException.class,
                  () ->
                      transactions.executeWithoutResult(
                          status -> access.lock(member, Kind.CANVAS, canvas)))
              .reason());
    }
  }

  /** Placement writes keep ordered edges and enforce resource-kind and replay boundaries. */
  @Test
  void placementsMoveAndDeleteOrderedResources() {
    try (var context = serviceContext()) {
      var spaces = context.getBean(WorkspaceService.class);
      var folders = context.getBean(FolderService.class);
      var placements = context.getBean(WorkspacePlacements.class);
      var owner = testUser(context, "placement-owner");
      var space = create(spaces, owner, "Placement").id();
      var jdbc = context.getBean(JdbcClient.class);
      UUID root =
          jdbc.sql("select id from workspace_folder where workspace_id = :space")
              .param("space", space)
              .query(UUID.class)
              .single();
      var destination =
          folders.create(
              owner, space, UUID.randomUUID(), new FolderService.Create(null, "Destination", 0));
      UUID first = UUID.randomUUID();
      UUID second = UUID.randomUUID();
      jdbc.sql("insert into canvas_document (id, title) values (:id, 'First')")
          .param("id", first)
          .update();
      jdbc.sql("insert into canvas_document (id, title) values (:id, 'Second')")
          .param("id", second)
          .update();
      String firstHash = WorkspacePlacements.fingerprint("first");
      placements.insert(
          space, root, first, ResourceOwnership.Kind.CANVAS, null, firstHash, 1, null);
      placements.insert(
          space,
          root,
          second,
          ResourceOwnership.Kind.CANVAS,
          null,
          WorkspacePlacements.fingerprint("second"),
          2,
          null);

      assertEquals(
          List.of(second, first),
          placements.list(space).stream().map(WorkspacePlacements.Edge::id).toList());
      assertEquals(first, placements.require(space, first, ResourceOwnership.Kind.CANVAS).id());
      assertEquals(
          "RESOURCE_NOT_FOUND",
          assertThrows(
                  DomainException.class,
                  () -> placements.require(space, first, ResourceOwnership.Kind.SESSION))
              .reason());
      assertEquals(first, placements.replay(space, first, firstHash).orElseThrow().id());
      assertEquals(
          "IDEMPOTENCY_KEY_REUSED",
          assertThrows(DomainException.class, () -> placements.replay(space, first, "different"))
              .reason());

      placements.move(
          space,
          placements.require(space, first, ResourceOwnership.Kind.CANVAS),
          destination.id(),
          null);
      assertEquals(destination.id(), placements.find(space, first).orElseThrow().folderId());
      placements.delete(space, placements.require(space, second, ResourceOwnership.Kind.CANVAS));
      assertEquals(
          List.of(first),
          placements.list(space).stream().map(WorkspacePlacements.Edge::id).toList());
      assertThrows(DomainException.class, () -> placements.requireFolder(space, UUID.randomUUID()));
    }
  }

  /**
   * Admin configuration normalizes titles and can archive and restore the final active member
   * space.
   */
  @Test
  void adminPatchNormalizesAndRestoresAnArchivedWorkspace() {
    try (var context = serviceContext()) {
      var service = context.getBean(WorkspaceService.class);
      var owner = testUser(context, "space-patch-owner");
      var outsider = testMember(context, "space-patch-outsider");
      var first = create(service, owner, "First");
      var second = create(service, owner, "Second");

      var renamed =
          service.patch(
              owner,
              first.id(),
              new WorkspaceService.Patch(0, "  Normalized  ", null, null, null, true));
      assertEquals("Normalized", renamed.title());
      assertEquals(1, renamed.version());
      assertEquals(true, renamed.defaultYoloEnabled());
      assertEquals(false, service.allows(outsider, first.id()));
      assertEquals(
          DomainErrorCode.FORBIDDEN,
          assertThrows(
                  DomainException.class,
                  () ->
                      service.patch(
                          outsider,
                          first.id(),
                          new WorkspaceService.Patch(1, null, null, null, null, null)))
              .code());

      var archived =
          service.patch(
              owner, first.id(), new WorkspaceService.Patch(1, null, true, null, null, null));
      assertEquals(2, archived.version());
      assertEquals(first.id(), service.list(owner).get(1).id());
      assertTrue(
          service
                  .patch(
                      owner,
                      second.id(),
                      new WorkspaceService.Patch(0, null, true, null, null, null))
                  .archivedAt()
              != null);
      var restored =
          service.patch(
              owner, first.id(), new WorkspaceService.Patch(2, null, false, null, null, null));
      assertEquals(null, restored.archivedAt());
      assertEquals(3, restored.version());
    }
  }

  /** A fresh workspace starts without membership; only current members see it in their list. */
  @Test
  void membershipSeparatesAdministrationFromWorkspaceReads() {
    try (var context = serviceContext()) {
      var service = context.getBean(WorkspaceService.class);
      var admin = testUser(context, "membership-admin");
      var member = testMember(context, "membership-user");
      var workspace =
          service.create(
              admin,
              UUID.randomUUID(),
              new WorkspaceService.Create("Membership", "Root", null, null, false));

      assertEquals(0, service.list(admin).size());
      assertTrue(service.adminList(admin).contains(workspace));
      assertFalse(service.allows(member, workspace.id()));
      assertEquals(0, service.list(member).size());
      assertEquals(
          DomainErrorCode.NOT_FOUND,
          assertThrows(DomainException.class, () -> service.get(member, workspace.id())).code());
      service.addMember(admin, workspace.id(), member.userId());
      service.addMember(admin, workspace.id(), member.userId());
      assertTrue(service.allows(member, workspace.id()));
      assertEquals(1, service.list(member).size());
      assertEquals(
          workspace,
          new TransactionTemplate(context.getBean(JdbcTransactionManager.class))
              .execute(status -> service.lock(member, workspace.id())));
      var summaries = service.members(admin, workspace.id());
      assertEquals(1, summaries.size());
      assertEquals(member.userId(), summaries.getFirst().userId());
      assertEquals("membership-user", summaries.getFirst().username());
      service.removeMember(admin, workspace.id(), member.userId());
      service.removeMember(admin, workspace.id(), member.userId());
      assertFalse(service.allows(member, workspace.id()));
      assertEquals(0, service.list(member).size());
    }
  }

  /** Only actual membership changes and a current-member metadata update notify this user. */
  @Test
  void memberAndMetadataNotificationsUseListChannelWithoutDuplicates() throws SQLException {
    try (var context = serviceContext();
        var listener =
            DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
        var statement = listener.createStatement()) {
      statement.execute("listen " + WorkspaceNotifications.WORKSPACES_CHANNEL);
      var service = context.getBean(WorkspaceService.class);
      var admin = testUser(context, "notify-admin");
      var member = testMember(context, "notify-member");
      var workspace =
          service.create(
              admin,
              UUID.randomUUID(),
              new WorkspaceService.Create("Notify members", "Root", null, null, false));
      UUID id = workspace.id();
      UUID user = member.userId();
      service.addMember(admin, id, user);
      service.addMember(admin, id, user);
      service.patch(
          admin, id, new WorkspaceService.Patch(0, "Renamed with member", null, null, null, null));
      service.removeMember(admin, id, user);
      service.removeMember(admin, id, user);
      service.patch(
          admin,
          id,
          new WorkspaceService.Patch(1, "Renamed without member", null, null, null, null));
      statement.execute("select 1"); // Drain notifications queued by the committed transactions.
      var notifications = listener.unwrap(PGConnection.class).getNotifications();
      assertNotNull(notifications);
      assertEquals(
          List.of(user + ":" + id + ":added", user.toString(), user + ":" + id + ":removed"),
          Arrays.stream(notifications).map(PGNotification::getParameter).toList());
    }
  }

  /** Member removal suspends its schedules in the same transaction, including rollback. */
  @Test
  void memberRemovalSuspendsScheduleWorkAtomically() {
    try (var context = serviceContext()) {
      var service = context.getBean(WorkspaceService.class);
      var jdbc = context.getBean(JdbcClient.class);
      var admin = testUser(context, "schedule-admin");
      var member = testMember(context, "scheduled-member");
      var workspace = create(service, admin, "Schedule membership");
      service.addMember(admin, workspace.id(), member.userId());
      var other = create(service, admin, "Other schedule workspace");
      service.addMember(admin, other.id(), member.userId());
      UUID schedule = scheduledWork(jdbc, workspace.id(), member.userId());
      UUID otherSchedule = scheduledWork(jdbc, other.id(), member.userId());
      UUID adminSchedule = scheduledWork(jdbc, workspace.id(), admin.userId());

      assertThrows(
          IllegalStateException.class,
          () ->
              new TransactionTemplate(context.getBean(JdbcTransactionManager.class))
                  .executeWithoutResult(
                      status -> {
                        service.removeMember(admin, workspace.id(), member.userId());
                        throw new IllegalStateException("rollback membership and suspension");
                      }));
      assertTrue(service.allows(member, workspace.id()));
      assertScheduleState(jdbc, schedule, true, 1);

      service.removeMember(admin, workspace.id(), member.userId());
      assertFalse(service.allows(member, workspace.id()));
      assertScheduleState(jdbc, schedule, false, 2);
      assertScheduleState(jdbc, otherSchedule, true, 1);
      assertScheduleState(jdbc, adminSchedule, true, 1);

      context.getBean(StudioAccountService.class).update(member.userId(), null, null, null, false);
      assertTrue(
          service.allows(member, other.id())); // Disabling the account does not remove membership.
      service.addMember(admin, other.id(), member.userId()); // An existing assignment is a no-op.
      assertEquals(
          "USER_DISABLED",
          assertThrows(
                  DomainException.class,
                  () -> service.addMember(admin, workspace.id(), member.userId()))
              .reason());
      assertScheduleState(jdbc, schedule, false, 2);
      assertScheduleState(jdbc, otherSchedule, false, 2);
      assertScheduleState(jdbc, adminSchedule, true, 1);
    }
  }

  private static UUID scheduledWork(JdbcClient jdbc, UUID workspace, UUID user) {
    UUID schedule = UUID.randomUUID();
    String agent = "workspace-test-agent";
    jdbc.sql("insert into agent (name, config) values (:agent, '{}'::jsonb) on conflict do nothing")
        .param("agent", agent)
        .update();
    jdbc.sql(
            """
        insert into workspace_schedule
            (id, workspace_id, title, message, enabled, trigger, time_zone,
             run_as_user_id, create_request_hash, target_type, folder_id, agent_name)
        values (:id, :workspace, 'Test schedule', 'Run', true, '{}'::jsonb, 'UTC',
                :user, repeat('0', 64), 'NEW_SESSION', :folder, :agent)
        """)
        .param("id", schedule)
        .param("workspace", workspace)
        .param("user", user)
        .param("folder", new WorkspacePlacements(jdbc).firstRootFolder(workspace))
        .param("agent", agent)
        .update();
    jdbc.sql(
            """
        insert into durable_work (target_type, target_id, available_at, wake_version)
        values ('SCHEDULE', :id, current_timestamp, 1)
        """)
        .param("id", schedule)
        .update();
    return schedule;
  }

  private static void assertScheduleState(JdbcClient jdbc, UUID id, boolean enabled, long version) {
    assertEquals(
        enabled,
        jdbc.sql("select enabled from workspace_schedule where id=:id")
            .param("id", id)
            .query(Boolean.class)
            .single());
    assertEquals(
        version,
        jdbc.sql("select version from workspace_schedule where id=:id")
            .param("id", id)
            .query(Long.class)
            .single());
    assertEquals(
        enabled ? 1L : 0L,
        jdbc.sql("select count(*) from durable_work where target_type='SCHEDULE' and target_id=:id")
            .param("id", id)
            .query(Long.class)
            .single());
  }

  /** Global title uniqueness and administrator authorization use the latest database role. */
  @Test
  void latestRoleAndGlobalTitleUniquenessAreEnforced() {
    try (var context = serviceContext()) {
      var service = context.getBean(WorkspaceService.class);
      var jdbc = context.getBean(JdbcClient.class);
      var actor = testMember(context, "stale-role-admin");
      jdbc.sql("update studio_user set role='ADMIN' where id=:id")
          .param("id", actor.userId())
          .update();
      var created =
          service.create(
              actor,
              UUID.randomUUID(),
              new WorkspaceService.Create("Global title", "Root", null, null, false));
      var anotherAdmin = testUser(context, "global-title-admin");
      assertEquals(
          "WORKSPACE_TITLE_EXISTS",
          assertThrows(
                  DomainException.class,
                  () ->
                      service.create(
                          anotherAdmin,
                          UUID.randomUUID(),
                          new WorkspaceService.Create(
                              "  GLOBAL TITLE ", "Root", null, null, false)))
              .reason());
      jdbc.sql("update studio_user set role='USER' where id=:id")
          .param("id", actor.userId())
          .update();
      assertEquals(
          DomainErrorCode.FORBIDDEN,
          assertThrows(
                  DomainException.class,
                  () ->
                      service.patch(
                          actor,
                          created.id(),
                          new WorkspaceService.Patch(0, "Changed", null, null, null, null)))
              .code());
    }
  }

  private static void assertNowaitBlocked(Connection connection, String sql, UUID... parameters)
      throws SQLException {
    try (var statement = connection.prepareStatement(sql)) {
      for (int i = 0; i < parameters.length; i++) {
        statement.setObject(i + 1, parameters[i]);
      }
      var error = assertThrows(PSQLException.class, statement::executeQuery);
      assertEquals("55P03", error.getSQLState());
    }
  }

  private static UUID placeCanvas(JdbcClient jdbc, UUID space) {
    UUID canvas = UUID.randomUUID();
    jdbc.sql("insert into canvas_document (id, title) values (:id, 'Canvas')")
        .param("id", canvas)
        .update();
    jdbc.sql(
            """
        insert into workspace_resource (workspace_id, folder_id, position, canvas_id)
        select workspace_id, id, 0, :canvas from workspace_folder where workspace_id = :space
        """)
        .param("canvas", canvas)
        .param("space", space)
        .update();
    return canvas;
  }

  private static boolean archive(
      WorkspaceService service, StudioPrincipal admin, UUID id, CyclicBarrier barrier)
      throws Exception {
    barrier.await(5, TimeUnit.SECONDS);
    return service
            .patch(admin, id, new WorkspaceService.Patch(0, null, true, null, null, null))
            .archivedAt()
        != null;
  }

  private static WorkspaceService.Space create(
      WorkspaceService service, StudioPrincipal owner, String title) {
    var space =
        service.create(
            owner,
            UUID.randomUUID(),
            new WorkspaceService.Create(title, "Root", null, null, false));
    service.addMember(owner, space.id(), owner.userId());
    return space;
  }

  private static StudioPrincipal testUser(
      AnnotationConfigApplicationContext context, String username) {
    UUID id = UUID.randomUUID();
    context
        .getBean(JdbcClient.class)
        .sql(
            """
        insert into studio_user (id, username, role, password_hash)
        values (:id, :username, 'ADMIN', '{noop}workspace-test-password')
        """)
        .param("id", id)
        .param("username", username)
        .update();
    return new StudioPrincipal(id, username, StudioRole.ADMIN);
  }

  private static StudioPrincipal testMember(
      AnnotationConfigApplicationContext context, String username) {
    UUID id = UUID.randomUUID();
    context
        .getBean(JdbcClient.class)
        .sql(
            "insert into studio_user (id, username, role, password_hash) values (:id, :username, 'USER', '{noop}workspace-test-password')")
        .param("id", id)
        .param("username", username)
        .update();
    return new StudioPrincipal(id, username, StudioRole.USER);
  }

  private static AnnotationConfigApplicationContext serviceContext() {
    var dataSource =
        new DriverManagerDataSource(
            POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
    var context = new AnnotationConfigApplicationContext();
    context.register(
        TransactionConfig.class,
        AccountConfig.class,
        WorkspaceService.class,
        WorkspaceScheduleSuspension.class,
        FolderService.class,
        WorkspaceResourceOwnership.class,
        WorkspacePlacements.class,
        HarnessPlacementQuery.class,
        ResourceAccess.class,
        StudioUserLock.class);
    context.registerBean(JsonMapper.class, () -> JsonMapper.builder().build());
    context.registerBean(JdbcClient.class, () -> JdbcClient.create(dataSource));
    context.registerBean(NotificationBus.class, () -> mock(NotificationBus.class));
    context.registerBean(
        JdbcTransactionManager.class, () -> new JdbcTransactionManager(dataSource));
    context.refresh();
    return context;
  }

  @EnableTransactionManagement(proxyTargetClass = true)
  static class TransactionConfig {}

  @ComponentScan(
      basePackages = "fun.fengwk.kkstudio.platform.account",
      useDefaultFilters = false,
      includeFilters = {
        @ComponentScan.Filter(
            type = FilterType.ASSIGNABLE_TYPE,
            classes = StudioAccountService.class),
        @ComponentScan.Filter(type = FilterType.REGEX, pattern = ".*StudioAccountRepository")
      })
  static class AccountConfig {}

  /** Root directories share the same uniqueness boundary despite a null parent. */
  @Test
  void nullParentStillEnforcesSiblingName() throws SQLException {
    try (var connection =
            DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
        var sql = connection.createStatement()) {
      connection.setAutoCommit(false);
      sql.executeUpdate(
          """
          insert into studio_user (id, username, role, password_hash)
          values ('00000000-0000-0000-0000-000000000013', 'folder-constraint-owner', 'USER', '{noop}workspace-test-password')
          """);
      sql.executeUpdate(
          """
          insert into workspace (id, title, title_key, create_request_hash)
          values ('00000000-0000-0000-0000-000000000010', 'Test A', 'test a', repeat('0', 64))
          """);
      sql.executeUpdate(
          """
          insert into workspace_folder (id, workspace_id, name, name_key, position)
          values ('00000000-0000-0000-0000-000000000011', '00000000-0000-0000-0000-000000000010', 'Root', 'root', 0)
          """);
      var error =
          assertThrows(
              PSQLException.class,
              () ->
                  sql.executeUpdate(
                      """
          insert into workspace_folder (id, workspace_id, name, name_key, position)
          values ('00000000-0000-0000-0000-000000000012', '00000000-0000-0000-0000-000000000010', 'ROOT', 'root', 1)
          """));
      assertEquals("uk_workspace_folder_name", error.getServerErrorMessage().getConstraint());
      connection.rollback();
    }
  }

  /** Swaps may temporarily collide, but a duplicate position cannot commit. */
  @Test
  void positionUniquenessIsDeferredUntilCommit() throws SQLException {
    try (var connection =
            DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
        var sql = connection.createStatement()) {
      connection.setAutoCommit(false);
      sql.executeUpdate(
          """
          insert into studio_user (id, username, role, password_hash)
          values ('00000000-0000-0000-0000-000000000023', 'position-constraint-owner', 'USER', '{noop}workspace-test-password')
          """);
      sql.executeUpdate(
          """
          insert into workspace (id, title, title_key, create_request_hash)
          values ('00000000-0000-0000-0000-000000000020', 'Test B', 'test b', repeat('0', 64))
          """);
      assertEquals(
          2,
          sql.executeUpdate(
              """
          insert into workspace_folder (id, workspace_id, name, name_key, position) values
              ('00000000-0000-0000-0000-000000000021', '00000000-0000-0000-0000-000000000020', 'A', 'a', 0),
              ('00000000-0000-0000-0000-000000000022', '00000000-0000-0000-0000-000000000020', 'B', 'b', 0)
          """));
      var error = assertThrows(PSQLException.class, connection::commit);
      assertEquals("uk_workspace_folder_position", error.getServerErrorMessage().getConstraint());
      connection.rollback();
    }
  }
}
