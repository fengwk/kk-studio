package fun.fengwk.kkstudio.web;

import static org.junit.jupiter.api.Assertions.assertFalse;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.web.EnvironmentExecProcessIntegrationTest.CapabilityOutcome;

import java.net.URI;
import java.nio.file.Path;

/** One live shell authorization backed by a real Go daemon and the Spring test server. */
record RealExecutionCli(
    JsonMapper json,
    URI studio,
    EnvironmentId environment,
    Path workdir,
    Long sessionId,
    Long threadId,
    Long controlId,
    Command command,
    AutoCloseable daemon)
    implements AutoCloseable {

  @FunctionalInterface
  interface Command {
    CapabilityOutcome run(boolean jsonOutput, String... args) throws Exception;
  }

  /** Pass individual CLI arguments; the launcher supplies --json and shell quoting. */
  CapabilityOutcome run(String... args) throws Exception {
    return command.run(true, args);
  }

  CapabilityOutcome text(String... args) throws Exception {
    return command.run(false, args);
  }

  JsonNode ok(String... args) throws Exception {
    var outcome = run(args);
    assertFalse(outcome.error(), () -> args[0] + " " + args[1] + ": " + outcome.text());
    return json.readTree(outcome.text());
  }

  @Override
  public void close() throws Exception {
    daemon.close();
  }
}
