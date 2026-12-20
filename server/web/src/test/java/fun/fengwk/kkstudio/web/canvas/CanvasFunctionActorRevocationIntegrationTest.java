package fun.fengwk.kkstudio.web.canvas;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import fun.fengwk.kkstudio.canvas.CanvasFunction;
import fun.fengwk.kkstudio.canvas.CanvasFunctionRun;
import fun.fengwk.kkstudio.canvas.CanvasFunctionRunStatus;
import fun.fengwk.kkstudio.canvas.CanvasFunctionUnknownResolution;
import fun.fengwk.kkstudio.canvas.CanvasFunctionVersion;
import fun.fengwk.kkstudio.canvas.CanvasTransform;
import fun.fengwk.kkstudio.canvas.NodeRecord;
import fun.fengwk.kkstudio.canvas.function.CanvasFunctionCatalog;
import fun.fengwk.kkstudio.canvas.function.CanvasFunctionFrozenRun;
import fun.fengwk.kkstudio.canvas.function.CanvasFunctionSubmitState;
import fun.fengwk.kkstudio.canvas.function.CanvasJson;
import fun.fengwk.kkstudio.canvas.infra.function.CanvasFunctionRunStateCodec;
import fun.fengwk.kkstudio.canvas.infra.function.CanvasFunctionRunTransactions;
import fun.fengwk.kkstudio.canvas.infra.function.CanvasFunctionWorker;
import fun.fengwk.kkstudio.canvas.infra.function.ClaimedRun;
import fun.fengwk.kkstudio.canvas.infra.function.fake.FakeCanvasFunctionConfiguration;
import fun.fengwk.kkstudio.canvas.infra.platform.PluginCanvasFunctionCatalogSource;
import fun.fengwk.kkstudio.canvas.infra.postgresql.CanvasFunctionWorkStore;
import fun.fengwk.kkstudio.canvas.infra.postgresql.PostgresqlCanvasFunctionRunRepository;
import fun.fengwk.kkstudio.canvas.infra.postgresql.PostgresqlCanvasStore;
import fun.fengwk.kkstudio.chatspace.ChatSpaceCanvases;
import fun.fengwk.kkstudio.chatspace.ChatSpaceService;
import fun.fengwk.kkstudio.chatspace.ChatSpaceShares;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.platform.account.StudioAccountService;
import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.account.StudioRole;
import fun.fengwk.kkstudio.platform.events.PostCommitDispatcher;
import fun.fengwk.kkstudio.platform.orchestration.SpaceRelations.AssetKind;
import fun.fengwk.kkstudio.platform.orchestration.SpaceRelations.Role;
import fun.fengwk.kkstudio.web.WebPostgresTestSupport;

import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** Real PostgreSQL coverage for stopping a Function Run after its ChatSpace actor is revoked. */
@Import(FakeCanvasFunctionConfiguration.class)
@TestPropertySource(
    properties = {
      "kk-studio.canvas.function.fake-enabled=true",
      "spring.datasource.hikari.maximum-pool-size=8"
    })
class CanvasFunctionActorRevocationIntegrationTest extends WebPostgresTestSupport {

  private static final Duration LEASE_DURATION = Duration.ofMinutes(2);
  private static final Duration REVOCATION_TIMEOUT = Duration.ofSeconds(8);

  @Autowired private StudioAccountService accounts;
  @Autowired private PostCommitDispatcher postCommitDispatcher;
  @Autowired private ChatSpaceService chatSpaces;
  @Autowired private ChatSpaceCanvases chatSpaceCanvases;
  @Autowired private ChatSpaceShares chatSpaceShares;
  @Autowired private PlatformTransactionManager transactionManager;
  @Autowired private PostgresqlCanvasStore canvasStore;
  @Autowired private PluginCanvasFunctionCatalogSource catalogSource;
  @Autowired private CanvasFunctionRunTransactions transactions;
  @Autowired private CanvasFunctionRunStateCodec stateCodec;
  @Autowired private PostgresqlCanvasFunctionRunRepository runs;
  @Autowired private CanvasFunctionWorkStore workStore;
  @Autowired private CanvasFunctionWorker worker;
  @Autowired private JdbcTemplate jdbc;

  private UUID ownerId;
  private UUID spaceId;
  private UUID canvasId;
  private UUID nodeId;
  private UUID requestId;
  private CanvasFunctionVersion version;
  private StudioPrincipal actor;

  @BeforeEach
  void createCanvasAndActor() {
    ownerId = accounts.create("canvas-revoke-owner", "password-123", StudioRole.USER).id();
    UUID actorId = accounts.create("canvas-revoke-actor", "password-123", StudioRole.USER).id();
    spaceId = chatSpaces.create(ownerId, "Actor revocation").id();
    canvasId =
        chatSpaceCanvases
            .create(
                ownerId,
                spaceId,
                UUID.randomUUID(),
                new ChatSpaceCanvases.CreateRequest(null, "Revocation canvas", 0))
            .canvasId();
    chatSpaces.putMember(ownerId, spaceId, actorId, Role.MEMBER);

    nodeId = UUID.randomUUID();
    requestId = UUID.randomUUID();
    canvasStore.addNode(
        new NodeRecord(
            nodeId,
            canvasId,
            "Image",
            new CanvasTransform(0, 0, 100, 100),
            null,
            new CanvasFunction("fake-image", CanvasJson.parseObject("{\"prompt\":\"test\"}"))));

    try (PluginCanvasFunctionCatalogSource.Lease lease = catalogSource.acquire(actorId)) {
      var definition = lease.catalog().find("fake-image").orElseThrow().function();
      version = new CanvasFunctionVersion(CanvasFunctionCatalog.definitionFingerprint(definition));
    }

    actor = new StudioPrincipal(actorId, "canvas-revoke-actor", StudioRole.USER);
  }

  /** In-flight submission remains UNKNOWN after the notification has fenced stale worker writes. */
  @Test
  @Timeout(value = 20, unit = TimeUnit.SECONDS)
  void revocationStopsSubmittingRunAndFencesStaleWorkerWrites() throws Exception {
    CanvasFunctionRun initial =
        transactions.start(canvasId, nodeId, requestId.toString(), version, actor).run();
    assertEquals(CanvasFunctionRunStatus.READY, initial.status());

    ClaimedRun claim = workStore.claimNext(LEASE_DURATION, UUID.randomUUID()).orElseThrow();
    CanvasFunctionFrozenRun submitting =
        transactions.beginSubmit(stateCodec.decode(claim.run().stateJson()), claim.leaseToken());
    assertEquals(CanvasFunctionSubmitState.SUBMITTING, submitting.submitState());
    CanvasFunctionFrozenRun checkpointed =
        transactions.checkpoint(
            canvasId,
            nodeId,
            requestId,
            claim.leaseToken(),
            "EXTERNAL_SUBMISSION",
            Map.of("submission", "held"));
    assertEquals(CanvasFunctionSubmitState.SUBMITTING, checkpointed.submitState());
    long revisionBeforeRevocation = canvasStore.findDocument(canvasId).orElseThrow().revision();

    chatSpaces.removeMember(ownerId, spaceId, actor.userId());
    assertEquals(
        0,
        jdbc.queryForObject(
            "select count(*) from chat_space_member where chat_space_id = ? and user_id = ?",
            Integer.class,
            spaceId,
            actor.userId()));

    CanvasFunctionRun stopped = awaitRunStatus(nodeId, CanvasFunctionRunStatus.UNKNOWN);
    assertEquals(requestId, stopped.requestId());
    assertEquals(actor.userId(), stopped.actorUserId());
    assertEquals(
        CanvasFunctionSubmitState.SUBMITTING, stateCodec.decode(stopped.stateJson()).submitState());
    long stoppedRevision = canvasStore.findDocument(canvasId).orElseThrow().revision();
    assertTrue(stoppedRevision > revisionBeforeRevocation);

    assertEquals(
        "RESOURCE_NOT_FOUND",
        assertThrows(
                DomainException.class,
                () ->
                    transactions.start(
                        canvasId, nodeId, UUID.randomUUID().toString(), version, actor))
            .reason());
    StudioPrincipal owner = new StudioPrincipal(ownerId, "canvas-revoke-owner", StudioRole.USER);
    DomainException rejected =
        assertThrows(
            DomainException.class,
            () ->
                transactions.start(canvasId, nodeId, UUID.randomUUID().toString(), version, owner));
    assertEquals("FUNCTION_RUN_CONFLICT", rejected.reason());
    var checkpointRejected =
        assertThrows(
            RuntimeException.class,
            () ->
                transactions.checkpoint(
                    canvasId,
                    nodeId,
                    requestId,
                    claim.leaseToken(),
                    "STALE_CHECKPOINT",
                    Map.of("stale", true)));
    assertEquals(
        "Function Run actor no longer has access to this Canvas", checkpointRejected.getMessage());
    var completionRejected =
        assertThrows(
            RuntimeException.class,
            () ->
                transactions.completeSuccess(
                    checkpointed, claim.leaseToken(), checkpointed.outputResourceIds()));
    assertEquals(checkpointRejected.getMessage(), completionRejected.getMessage());
    assertEquals(stoppedRevision, canvasStore.findDocument(canvasId).orElseThrow().revision());
    assertEquals(CanvasFunctionRunStatus.UNKNOWN, runs.findByNodeId(nodeId).orElseThrow().status());
    assertFalse(workStore.claimNext(LEASE_DURATION, UUID.randomUUID()).isPresent());
    assertEquals(
        0,
        jdbc.queryForObject(
            "select count(*) from durable_work where target_type = 'CANVAS_RUN' and target_id = ?",
            Integer.class,
            nodeId));
  }

  /** Removal stops READY work after commit so re-adding the actor cannot revive it. */
  @Test
  @Timeout(value = 20, unit = TimeUnit.SECONDS)
  void removeAndReAddMemberCannotReviveReadyRun() throws InterruptedException {
    transactions.start(canvasId, nodeId, requestId.toString(), version, actor);

    var revoke = new TransactionTemplate(transactionManager);
    revoke.executeWithoutResult(
        status -> {
          chatSpaces.removeMember(ownerId, spaceId, actor.userId());
          assertEquals(0, memberCount());
          status.setRollbackOnly();
        });
    assertEquals(1, memberCount());
    assertEquals(CanvasFunctionRunStatus.READY, runs.findByNodeId(nodeId).orElseThrow().status());
    assertEquals(1, durableCanvasWorkCount());

    chatSpaces.removeMember(ownerId, spaceId, actor.userId());
    assertEquals(0, memberCount());
    CanvasFunctionRun stopped = awaitRunStatus(nodeId, CanvasFunctionRunStatus.FAILED);
    assertEquals(CanvasFunctionRunStatus.FAILED, stopped.status());
    assertEquals("Function Run actor no longer has access to this Canvas", stopped.error());
    assertEquals(0, durableCanvasWorkCount());

    chatSpaces.putMember(ownerId, spaceId, actor.userId(), Role.MEMBER);
    assertEquals(1, memberCount());

    assertEquals(CanvasFunctionRunStatus.FAILED, runs.findByNodeId(nodeId).orElseThrow().status());
    assertEquals(
        CanvasFunctionRunStatus.FAILED,
        transactions.start(canvasId, nodeId, requestId.toString(), version, actor).run().status());
    assertEquals(0, durableCanvasWorkCount());
  }

  /** Removal stops UNKNOWN work after commit so re-adding the actor cannot resume it. */
  @Test
  @Timeout(value = 20, unit = TimeUnit.SECONDS)
  void removeAndReAddMemberCannotResumeUnknownRun() throws Exception {
    transactions.start(canvasId, nodeId, requestId.toString(), version, actor);
    ClaimedRun claim = workStore.claimNext(LEASE_DURATION, UUID.randomUUID()).orElseThrow();
    CanvasFunctionFrozenRun submitting =
        transactions.beginSubmit(stateCodec.decode(claim.run().stateJson()), claim.leaseToken());
    assertTrue(transactions.markUnknown(nodeId, requestId, claim.leaseToken(), "uncertain result"));
    assertEquals(CanvasFunctionSubmitState.SUBMITTING, submitting.submitState());

    chatSpaces.removeMember(ownerId, spaceId, actor.userId());
    assertEquals(0, memberCount());
    awaitPostCommitBarrier();
    CanvasFunctionRun stopped = runs.findByNodeId(nodeId).orElseThrow();
    assertEquals(CanvasFunctionRunStatus.UNKNOWN, stopped.status());
    assertEquals("Function Run actor no longer has access to this Canvas", stopped.error());
    assertEquals(
        CanvasFunctionSubmitState.SUBMITTING, stateCodec.decode(stopped.stateJson()).submitState());
    assertEquals(0, durableCanvasWorkCount());

    chatSpaces.putMember(ownerId, spaceId, actor.userId(), Role.MEMBER);
    assertEquals(1, memberCount());

    DomainException rejected =
        assertThrows(
            DomainException.class,
            () ->
                transactions.resolve(
                    canvasId,
                    nodeId,
                    requestId.toString(),
                    CanvasFunctionUnknownResolution.RESUME,
                    "verified after re-add",
                    actor));
    assertEquals("FUNCTION_RUN_CONFLICT", rejected.reason());
    assertEquals(CanvasFunctionRunStatus.UNKNOWN, runs.findByNodeId(nodeId).orElseThrow().status());
    assertEquals(0, durableCanvasWorkCount());
  }

  /** A trigger waits for the space's share mutation, then uses its independent membership grant. */
  @Test
  @Timeout(value = 20, unit = TimeUnit.SECONDS)
  void unsharingAgentAndEnvironmentDoesNotStopCanvasRun() throws Exception {
    UUID environmentId = UUID.randomUUID();
    UUID agentId = UUID.randomUUID();
    jdbc.update(
        "insert into environment(id, owner_user_id, name, daemon_config) "
            + "values (?, ?, ?, '{}'::jsonb)",
        environmentId,
        ownerId,
        "canvas-revoke-environment");
    jdbc.update(
        "insert into agent(id, owner_user_id, name, driver, config) "
            + "values (?, ?, ?, 'local', ?::jsonb)",
        agentId,
        ownerId,
        "canvas-revoke-agent",
        "{\"environmentId\":\""
            + environmentId
            + "\",\"tools\":[],\"skills\":[],\"subagents\":[]}");
    chatSpaceShares.share(ownerId, spaceId, AssetKind.ENVIRONMENT, environmentId);
    chatSpaceShares.share(ownerId, spaceId, AssetKind.AGENT, agentId);
    var blockerPid = new AtomicInteger();
    var unshared = new CountDownLatch(1);
    var commit = new CountDownLatch(1);
    try (var pool = Executors.newFixedThreadPool(2)) {
      var removal =
          pool.submit(
              () ->
                  new TransactionTemplate(transactionManager)
                      .executeWithoutResult(
                          status -> {
                            chatSpaceShares.unshare(
                                ownerId, spaceId, AssetKind.ENVIRONMENT, environmentId);
                            chatSpaceShares.unshare(ownerId, spaceId, AssetKind.AGENT, agentId);
                            blockerPid.set(
                                jdbc.queryForObject("select pg_backend_pid()", Integer.class));
                            unshared.countDown();
                            try {
                              assertTrue(commit.await(10, TimeUnit.SECONDS));
                            } catch (InterruptedException interrupted) {
                              Thread.currentThread().interrupt();
                              throw new AssertionError(interrupted);
                            }
                          }));
      try {
        assertTrue(unshared.await(5, TimeUnit.SECONDS));
        var trigger =
            pool.submit(
                () -> transactions.start(canvasId, nodeId, requestId.toString(), version, actor));
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        boolean blocked = false;
        while (!blocked && System.nanoTime() < deadline) {
          blocked =
              Boolean.TRUE.equals(
                  jdbc.queryForObject(
                      """
              select exists (select 1 from pg_stat_activity
                where ? = any(pg_blocking_pids(pid)))
              """,
                      Boolean.class,
                      blockerPid.get()));
        }
        assertTrue(blocked, "trigger must wait on its space qualification");
        commit.countDown();
        removal.get(5, TimeUnit.SECONDS);
        assertEquals(
            CanvasFunctionRunStatus.READY, trigger.get(5, TimeUnit.SECONDS).run().status());
      } finally {
        commit.countDown();
      }
    }
    awaitPostCommitBarrier();
    assertEquals(1, durableCanvasWorkCount());
  }

  /** A disabled account loses queued work even though it is still a member. */
  @Test
  @Timeout(value = 20, unit = TimeUnit.SECONDS)
  void disableStopsQueuedRunBeforeSubmission() throws Exception {
    transactions.start(canvasId, nodeId, requestId.toString(), version, actor);
    accounts.update(actor.userId(), null, null, null, false);
    CanvasFunctionRun stopped = awaitRunStatus(nodeId, CanvasFunctionRunStatus.FAILED);
    assertEquals(actor.userId(), stopped.actorUserId());
    assertEquals(0, stopped.attempt());
    assertEquals(
        CanvasFunctionSubmitState.PENDING, stateCodec.decode(stopped.stateJson()).submitState());
    assertEquals("Function Run actor no longer has access to this Canvas", stopped.error());
    assertFalse(workStore.claimNext(LEASE_DURATION, UUID.randomUUID()).isPresent());
  }

  /** Recovery must stop a revoked run even when no notification is delivered. */
  @Test
  void recoveryRechecksActorWithoutNotification() {
    transactions.start(canvasId, nodeId, requestId.toString(), version, actor);
    // Change the authority row without publishing a hint, simulating missed delivery.
    jdbc.update(
        "update studio_user set disabled_at = current_timestamp where id = ?", actor.userId());
    ClaimedRun claim = workStore.claimNext(LEASE_DURATION, UUID.randomUUID()).orElseThrow();
    worker.run(claim);
    CanvasFunctionRun stopped = runs.findByNodeId(nodeId).orElseThrow();
    assertEquals(CanvasFunctionRunStatus.FAILED, stopped.status());
    assertEquals(
        CanvasFunctionSubmitState.PENDING, stateCodec.decode(stopped.stateJson()).submitState());
    assertEquals("Function Run actor no longer has access to this Canvas", stopped.error());
    assertFalse(runs.ownsRunningRequest(canvasId, nodeId, requestId, claim.leaseToken()));
  }

  private int memberCount() {
    return jdbc.queryForObject(
        "select count(*) from chat_space_member where chat_space_id = ? and user_id = ?",
        Integer.class,
        spaceId,
        actor.userId());
  }

  private int durableCanvasWorkCount() {
    return jdbc.queryForObject(
        "select count(*) from durable_work where target_type = 'CANVAS_RUN' and target_id = ?",
        Integer.class,
        nodeId);
  }

  private void awaitPostCommitBarrier() throws Exception {
    FutureTask<Void> barrier = new FutureTask<>(() -> null);
    postCommitDispatcher.submit("CanvasFunctionActorRevocationIntegrationTest barrier", barrier);
    barrier.get(5, TimeUnit.SECONDS);
  }

  private CanvasFunctionRun awaitRunStatus(UUID nodeId, CanvasFunctionRunStatus expected)
      throws InterruptedException {
    long deadline = System.nanoTime() + REVOCATION_TIMEOUT.toNanos();
    CanvasFunctionRun current;
    do {
      current = runs.findByNodeId(nodeId).orElseThrow();
      if (current.status() == expected) {
        return current;
      }
      Thread.sleep(25);
    } while (System.nanoTime() < deadline);
    assertEquals(expected, current.status(), "ChatSpace access revocation was not consumed");
    return current;
  }
}
