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

import fun.fengwk.kkstudio.canvas.CanvasFunction;
import fun.fengwk.kkstudio.canvas.CanvasFunctionRun;
import fun.fengwk.kkstudio.canvas.CanvasFunctionRunStatus;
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
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.platform.account.StudioAccountService;
import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.account.StudioRole;
import fun.fengwk.kkstudio.platform.orchestration.ChatSpaceRelations.Role;
import fun.fengwk.kkstudio.web.WebPostgresTestSupport;

import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/** Real PostgreSQL coverage for stopping a Function Run after its ChatSpace actor is revoked. */
@Import(FakeCanvasFunctionConfiguration.class)
@TestPropertySource(properties = "kk-studio.canvas.function.fake-enabled=true")
class CanvasFunctionActorRevocationIntegrationTest extends WebPostgresTestSupport {

  private static final Duration LEASE_DURATION = Duration.ofMinutes(2);
  private static final Duration REVOCATION_TIMEOUT = Duration.ofSeconds(8);

  @Autowired private StudioAccountService accounts;
  @Autowired private ChatSpaceService chatSpaces;
  @Autowired private ChatSpaceCanvases chatSpaceCanvases;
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
