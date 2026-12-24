package fun.fengwk.kkstudio.web.canvas;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;

import fun.fengwk.kkstudio.canvas.CanvasFunction;
import fun.fengwk.kkstudio.canvas.CanvasFunctionRunStatus;
import fun.fengwk.kkstudio.canvas.CanvasFunctionVersion;
import fun.fengwk.kkstudio.canvas.CanvasTransform;
import fun.fengwk.kkstudio.canvas.NodeRecord;
import fun.fengwk.kkstudio.canvas.function.CanvasFunctionCatalog;
import fun.fengwk.kkstudio.canvas.function.CanvasJson;
import fun.fengwk.kkstudio.canvas.infra.function.CanvasFunctionRunTransactions;
import fun.fengwk.kkstudio.canvas.infra.function.fake.FakeCanvasFunctionConfiguration;
import fun.fengwk.kkstudio.canvas.infra.platform.PluginCanvasFunctionCatalogSource;
import fun.fengwk.kkstudio.canvas.infra.postgresql.PostgresqlCanvasStore;
import fun.fengwk.kkstudio.chatspace.ChatSpaceCanvases;
import fun.fengwk.kkstudio.chatspace.ChatSpaceService;
import fun.fengwk.kkstudio.platform.account.StudioAccountService;
import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.account.dto.StudioRole;
import fun.fengwk.kkstudio.platform.harness.access.SpaceRelations.Role;
import fun.fengwk.kkstudio.web.WebPostgresTestSupport;

import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/** Real PostgreSQL regression for post-commit revocation with one available Hikari connection. */
@Import(FakeCanvasFunctionConfiguration.class)
@TestPropertySource(
    properties = {
      "kk-studio.canvas.function.fake-enabled=true",
      // Two dedicated LISTEN connections leave one pooled connection for transactions.
      "spring.datasource.hikari.maximum-pool-size=3",
      "spring.datasource.hikari.connection-timeout=2000"
    })
class CanvasFunctionActorRevocationSingleConnectionPostgresIntegrationTest
    extends WebPostgresTestSupport {

  private static final Duration REVOCATION_TIMEOUT = Duration.ofSeconds(8);

  @Autowired private StudioAccountService accounts;
  @Autowired private ChatSpaceService chatSpaces;
  @Autowired private ChatSpaceCanvases chatSpaceCanvases;
  @Autowired private PostgresqlCanvasStore canvasStore;
  @Autowired private PluginCanvasFunctionCatalogSource catalogSource;
  @Autowired private CanvasFunctionRunTransactions transactions;
  @Autowired private JdbcTemplate jdbc;

  // A post-commit listener must stop queued Canvas work without needing a second pool connection.
  @Test
  @Timeout(value = 20, unit = TimeUnit.SECONDS)
  void revocationStopsQueuedRunWithSingleConnectionPool() throws InterruptedException {
    UUID ownerId = accounts.create("canvas-pool-owner", "password-123", StudioRole.USER).id();
    UUID actorId = accounts.create("canvas-pool-actor", "password-123", StudioRole.USER).id();
    UUID spaceId = chatSpaces.create(ownerId, "Single-connection revocation").id();
    UUID canvasId =
        chatSpaceCanvases
            .create(
                ownerId,
                spaceId,
                UUID.randomUUID(),
                new ChatSpaceCanvases.CreateRequest(null, "Pool regression", 0))
            .canvasId();
    chatSpaces.putMember(ownerId, spaceId, actorId, Role.MEMBER);

    UUID nodeId = UUID.randomUUID();
    canvasStore.addNode(
        new NodeRecord(
            nodeId,
            canvasId,
            "Image",
            new CanvasTransform(0, 0, 100, 100),
            null,
            new CanvasFunction("fake-image", CanvasJson.parseObject("{\"prompt\":\"test\"}"))));
    CanvasFunctionVersion version;
    try (PluginCanvasFunctionCatalogSource.Lease lease = catalogSource.acquire(actorId)) {
      var definition = lease.catalog().find("fake-image").orElseThrow().function();
      version = new CanvasFunctionVersion(CanvasFunctionCatalog.definitionFingerprint(definition));
    }
    var actor = new StudioPrincipal(actorId, "canvas-pool-actor", StudioRole.USER);
    transactions.start(canvasId, nodeId, UUID.randomUUID().toString(), version, actor);

    chatSpaces.removeMember(ownerId, spaceId, actorId);

    long deadline = System.nanoTime() + REVOCATION_TIMEOUT.toNanos();
    while (System.nanoTime() < deadline) {
      CanvasFunctionRunStatus status =
          CanvasFunctionRunStatus.valueOf(
              jdbc.queryForObject(
                  "select status from canvas_function_run where node_id = ?",
                  String.class,
                  nodeId));
      int workCount =
          jdbc.queryForObject(
              "select count(*) from durable_work where target_kind = 'CANVAS_RUN' and target_id = ?",
              Integer.class,
              nodeId);
      if (status == CanvasFunctionRunStatus.FAILED && workCount == 0) {
        return;
      }
      Thread.sleep(25);
    }
    assertEquals(
        CanvasFunctionRunStatus.FAILED,
        CanvasFunctionRunStatus.valueOf(
            jdbc.queryForObject(
                "select status from canvas_function_run where node_id = ?", String.class, nodeId)));
    assertEquals(
        0,
        jdbc.queryForObject(
            "select count(*) from durable_work where target_kind = 'CANVAS_RUN' and target_id = ?",
            Integer.class,
            nodeId));
  }
}
