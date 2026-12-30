package fun.fengwk.kkstudio.web.daemon;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.annotation.DirtiesContext;
import tools.jackson.databind.JsonNode;

import fun.fengwk.kkstudio.harness.api.job.JobSource;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessJobCancelDTO;
import fun.fengwk.kkstudio.web.environment.DaemonBinary;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

@EnabledOnOs(OS.LINUX)
@EnabledIfEnvironmentVariable(named = "KK_LOCALAGENT_PRODUCTION_TEST", matches = "1")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_EACH_TEST_METHOD)
class LocalJobStopProductionChainTest extends LocalProductionChainSupport {
  @Test
  void stopsNativeClaudeJobAndKeepsTheSessionUsable(@TempDir Path files) throws Exception {
    var fixture = registerLocalFixture("native-job-fixture");
    var root = place(fixture.actor(), fixture.environment(), files);
    Path repo = DaemonBinary.repositoryRoot();
    Path distribution = Files.createDirectory(files.resolve("distribution"));
    Path bridge = Files.createDirectories(distribution.resolve("runtime/localagent"));
    Path cli = distribution.resolve("claude");
    String nativeJobId = "../job-1";
    Files.writeString(
        cli,
        Files.readString(repo.resolve("environment/localagent-bridge/fake-claude.mjs"))
            .replace("800 + index * 200", "10000 + index * 200")
            .replace(
                "const id = `job-${index + 1}`",
                "const id = index === 0 ? '" + nativeJobId + "' : `job-${index + 1}`"));
    Files.setPosixFilePermissions(cli, PosixFilePermissions.fromString("rwx------"));
    Files.createSymbolicLink(bridge.resolve("node"), localAgentTestNode());
    Files.copy(
        repo.resolve("environment/localagent-bridge/dist/bridge.mjs"),
        bridge.resolve("bridge.mjs"));
    DaemonBinary.build(repo, distribution.resolve("kk-cli"));
    Path log = files.resolve("daemon.log");
    var builder =
        daemonBuilder(
            files, distribution, fixture.environment(), fixture.token(), log, "home", origin());
    builder.environment().put("KK_FIXTURE_JOBS", "1");
    Process daemon = builder.start();
    try {
      awaitReady(daemon, fixture.environment(), log, "local-agent");
      workers.start();
      String thread = "/api/harness/threads/" + root.thread();
      var receipt =
          request(
              thread + "/turns",
              json.writeValueAsString(
                  Map.of(
                      "agentId",
                      fixture.agent(),
                      "expectedHeadEntryId",
                      root.head().toString(),
                      "contents",
                      List.of(Map.of("type", "TEXT", "text", "BEGIN TWO")))),
              UUID.randomUUID().toString(),
              200);
      String turn = receipt.path("controlId").asString();
      var active =
          await(
              () -> {
                var view = request(thread, null, null, 200);
                if (view.path("thread").path("status").asString().equals("IDLE")) {
                  throw new AssertionError(view.toString());
                }
                return view.path("jobs").size() == 2 ? view : null;
              },
              "two native jobs");
      Set<String> jobIds = new HashSet<>();
      for (JsonNode job : active.required("jobs")) {
        assertEquals(JobSource.NATIVE.name(), job.required("source").asString());
        jobIds.add(job.required("jobId").asString());
      }
      assertEquals(Set.of(nativeJobId, "job-2"), jobIds);
      String cancel =
          json.writeValueAsString(new HarnessJobCancelDTO(turn, JobSource.NATIVE, nativeJobId));
      request(thread + "/jobs/cancel", cancel, null, 204);
      await(
          () -> {
            var view = request(thread, null, null, 200);
            return view.path("entries").toString().contains("CANCELLED")
                ? view.path("entries")
                : null;
          },
          "native cancellation receipt");
      var settled =
          await(
              () -> {
                var view = request(thread, null, null, 200);
                return view.path("thread").path("status").asString().equals("IDLE") ? view : null;
              },
              "native session finishes other job");
      request(thread + "/jobs/cancel", cancel, null, 404);
      var history = request(thread, null, null, 200).path("entries");
      assertEquals(1, receipts(history, nativeJobId, "CANCELLED"));
      assertEquals(1, receipts(history, "job-2", "COMPLETED"));
      request(
          thread + "/turns",
          json.writeValueAsString(
              Map.of(
                  "agentId",
                  fixture.agent(),
                  "expectedHeadEntryId",
                  settled.path("thread").path("headEntryId").asString(),
                  "contents",
                  List.of(Map.of("type", "TEXT", "text", "PING")))),
          UUID.randomUUID().toString(),
          200);
      await(
          () -> {
            var view = request(thread, null, null, 200);
            return view.path("entries").toString().contains("PONG") ? view.path("entries") : null;
          },
          "native session continues after Job stop");
    } finally {
      workers.stop();
      stopDaemon(daemon);
    }
  }

  private static int receipts(JsonNode node, String jobId, String status) {
    int count =
        jobId.equals(node.path("jobId").asString())
                && status.equals(node.path("status").asString())
                && JobSource.NATIVE.name().equals(node.path("source").asString())
            ? 1
            : 0;
    for (JsonNode child : node) {
      count += receipts(child, jobId, status);
    }
    return count;
  }
}
