package fun.fengwk.kkstudio.platform.orchestration;

import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.threadState;
import static fun.fengwk.kkstudio.platform.harness.store.LocalTurnStoreTestSupport.jdbc;
import static fun.fengwk.kkstudio.platform.harness.store.LocalTurnStoreTestSupport.resetStore;
import static fun.fengwk.kkstudio.platform.harness.store.LocalTurnStoreTestSupport.seedEnvironment;
import static fun.fengwk.kkstudio.platform.harness.store.LocalTurnStoreTestSupport.seedLocalTurn;
import static fun.fengwk.kkstudio.platform.orchestration.OrchestrationTestIds.nextId;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.databind.json.JsonMapper;

import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.harness.runtime.driver.DriverRegistry;
import fun.fengwk.kkstudio.harness.runtime.testing.FakeAgentDriver;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentShareService;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionCall;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionErrorCode;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionIdentity;
import fun.fengwk.kkstudio.platform.harness.access.ExecutionLookup;
import fun.fengwk.kkstudio.platform.harness.access.ExecutionLookup.Execution;
import fun.fengwk.kkstudio.platform.harness.access.SpaceAccess;
import fun.fengwk.kkstudio.platform.harness.access.SpaceRelations.Placement;
import fun.fengwk.kkstudio.platform.harness.store.PublicThreadHistoryQuery;
import fun.fengwk.kkstudio.platform.temp.ExecutionTempPublisher;
import fun.fengwk.kkstudio.platform.temp.ExecutionTempPublisher.Publication;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Optional;
import java.util.UUID;

class SessionExportPostgresTest {
  @EnableTransactionManagement
  static class Transactions {}

  @Test
  void exportsEachUserHeadInItsOwnSnapshotAndPublishesOutsideIt(@TempDir Path directory)
      throws IOException {
    var store = resetStore();
    var env = EnvironmentId.of(nextId());
    seedEnvironment(env.value());
    var seed = seedLocalTurn(store, env, nextId());
    var runtime =
        spy(
            new HarnessRuntime(
                store, new DriverRegistry(new FakeAgentDriver("local")), () -> null));
    var session = runtime.findThreadState(seed.threadId()).orElseThrow().sessionId();
    var branch =
        store.transaction(
            tx -> {
              var id = tx.nextId();
              tx.threads()
                  .insert(
                      threadState(
                          id, session, seed.input(), "branch", false, 1, 0, tx.now(), tx.now()));
              return id;
            });
    var jdbc = jdbc();
    doAnswer(
            inv -> {
              assertThat(jdbc.queryForObject("show transaction_isolation", String.class))
                  .isEqualTo("repeatable read");
              assertThat(jdbc.queryForObject("show transaction_read_only", String.class))
                  .isEqualTo("on");
              return inv.callRealMethod();
            })
        .when(runtime)
        .getThreadHistory(anyLong());
    var execution =
        new Execution(
            seed.controlId(),
            seed.actor(),
            session,
            session,
            seed.threadId(),
            nextId(),
            env.value(),
            directory.toString(),
            nextId());
    var access = mock(SpaceAccess.class);
    var visible = Optional.of(new Placement(execution.space(), env.value(), "/fixture"));
    var otherSpace = Optional.of(new Placement(nextId(), env.value(), "/fixture"));
    when(access.visiblePlacement(execution.actor(), session))
        .thenReturn(otherSpace)
        .thenReturn(visible);
    var path = directory.resolve("thread-" + branch + "-history.md");
    var rootPath = directory.resolve("thread-" + seed.threadId() + "-history.md");
    ExecutionTempPublisher publisher =
        (target, name, stream, size, sha256, media) -> {
          assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
          assertThat(target).isEqualTo(execution.tempTarget());
          var output = directory.resolve(name);
          assertThat(output).isIn(path, rootPath);
          try {
            var bytes = stream.readNBytes(Math.toIntExact(size));
            assertThat(stream.read()).isEqualTo(-1);
            Files.write(output, bytes, StandardOpenOption.CREATE_NEW);
            return new Publication(UUID.randomUUID(), name, output.toString());
          } catch (IOException failure) {
            throw new UncheckedIOException(failure);
          }
        };
    var json = JsonMapper.builder().build();
    try (var context = new AnnotationConfigApplicationContext()) {
      context.registerBean(AgentShareService.class, () -> ExecutionTestRequests.grants("READ"));
      context.register(
          Transactions.class,
          ExecutionOperations.class,
          ExecutionSessionExportOperation.class,
          SessionExportService.class,
          ExecutionSessionHistory.class,
          PublicThreadHistoryQuery.class);
      context.registerBean(
          DataSourceTransactionManager.class,
          () -> new DataSourceTransactionManager(jdbc.getDataSource()));
      context.registerBean(JdbcClient.class, () -> JdbcClient.create(jdbc));
      context.registerBean(JsonMapper.class, () -> json);
      context.registerBean(HarnessRuntime.class, () -> runtime);
      context.registerBean(SpaceAccess.class, () -> access);
      context.registerBean(ExecutionTempPublisher.class, () -> publisher);
      context.registerBean(
          ExecutionLookup.class,
          () -> id -> Optional.of(execution).filter(active -> id.equals(1L)));
      context.refresh();
      var operations = context.getBean(ExecutionOperations.class);
      var call =
          ExecutionCall.newBuilder()
              .setOperation("session.export")
              .setExecution(
                  ExecutionIdentity.newBuilder()
                      .setExecutionId(1)
                      .setControlId(seed.controlId())
                      .setCwd(execution.cwd()))
              .addArgs(branch.toString())
              .build();
      assertThat(operations.handle(env, call).getErrorCode())
          .isEqualTo(ExecutionErrorCode.EXECUTION_FORBIDDEN);
      assertThat(path).doesNotExist();
      var result = operations.handle(env, call);
      assertThat(json.readTree(result.getResultJson()).path("path").asString())
          .isEqualTo(path.toString());
      assertThat(Files.readString(path))
          .contains("## branch (`" + branch + "`)")
          .doesNotContain("## main (`")
          .containsOnlyOnce("hello");
      var root = operations.handle(env, call.toBuilder().clearArgs().build());
      assertThat(json.readTree(root.getResultJson()).path("path").asString())
          .isEqualTo(rootPath.toString());
      assertThat(Files.readString(rootPath))
          .contains("## main (`" + seed.threadId() + "`)")
          .doesNotContain("## branch (`")
          .containsOnlyOnce("hello");
    }
  }
}
