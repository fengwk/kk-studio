package fun.fengwk.kkstudio.chatspace;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import fun.fengwk.kkstudio.common.json.JsonValues;
import fun.fengwk.kkstudio.common.result.TextResultContent;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityExecutionHandle;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityExecutionListener;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityExecutionRequest;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityIds;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityResult;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityTerminationCause;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityTransport;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityUnavailableException;

import java.time.Duration;
import java.util.List;
import java.util.UUID;

class SessionCwdProbeTest {

  private static final EnvironmentId ENVIRONMENT_ID =
      EnvironmentId.of(UUID.fromString("e30755ec-6f20-4a31-8a30-20d2c0304c5a"));
  private static final String CWD = "/host/work space";

  @Test
  void validProbeUsesFixedBoundedFindAndNeverReturnsFileNames() throws Exception {
    FakeTransport transport =
        new FakeTransport(
            (request, listener) ->
                listener.onComplete(result(request, false, "{}", "a-secret-file.txt")));

    SessionCwdProbe.Outcome outcome = new SessionCwdProbe(transport).probe(ENVIRONMENT_ID, CWD);

    assertEquals(SessionCwdProbe.Outcome.VALID, outcome);
    assertEquals(ENVIRONMENT_ID, transport.environmentId);
    assertEquals(EnvironmentCapabilityIds.FS_FIND_FILES, transport.request.descriptor().id());
    assertEquals(Duration.ofSeconds(15), transport.request.timeout());
    JsonNode arguments = JsonValues.readTree(transport.request.call().argumentsJson());
    assertEquals(CWD, arguments.get("path").stringValue());
    assertEquals("*", arguments.get("glob").stringValue());
    assertEquals(1, arguments.get("limit").intValue());
  }

  @Test
  void missingAndNonDirectoryPathsAreReportedAsInvalidWithoutDaemonText() throws Exception {
    for (String code : List.of("NOT_FOUND", "INVALID_ARGUMENT")) {
      FakeTransport transport =
          new FakeTransport(
              (request, listener) ->
                  listener.onComplete(result(request, true, code, "raw daemon detail")));

      assertEquals(
          SessionCwdProbe.Outcome.INVALID_CWD,
          new SessionCwdProbe(transport).probe(ENVIRONMENT_ID, CWD));
    }
  }

  @Test
  void unavailableEnvironmentIsDistinctFromFailedProbe() throws Exception {
    FakeTransport offline =
        new FakeTransport(
            (request, listener) -> {
              throw new EnvironmentCapabilityUnavailableException("private transport diagnostic");
            });
    assertEquals(
        SessionCwdProbe.Outcome.OFFLINE, new SessionCwdProbe(offline).probe(ENVIRONMENT_ID, CWD));

    FakeTransport failed =
        new FakeTransport(
            (request, listener) ->
                listener.onComplete(result(request, true, "PERMISSION_DENIED", "private")));
    assertEquals(
        SessionCwdProbe.Outcome.FAILED, new SessionCwdProbe(failed).probe(ENVIRONMENT_ID, CWD));
  }

  @Test
  void interruptedCallerCancelsRemoteProbe() {
    FakeTransport transport = new FakeTransport((request, listener) -> {});
    SessionCwdProbe probe = new SessionCwdProbe(transport);
    Thread.currentThread().interrupt();
    try {
      assertThrows(InterruptedException.class, () -> probe.probe(ENVIRONMENT_ID, CWD));
    } finally {
      Thread.interrupted();
    }
    assertEquals(
        EnvironmentCapabilityTerminationCause.CANCELLED, transport.handle.terminationCause);
  }

  @Test
  void blankPathIsInvalidWithoutCallingDaemon() throws Exception {
    FakeTransport transport = new FakeTransport((request, listener) -> {});

    SessionCwdProbe probe = new SessionCwdProbe(transport);
    assertEquals(SessionCwdProbe.Outcome.INVALID_CWD, probe.probe(ENVIRONMENT_ID, " "));
    assertEquals(SessionCwdProbe.Outcome.INVALID_CWD, probe.probe(ENVIRONMENT_ID, "relative/path"));
    assertNull(transport.request);
  }

  private static EnvironmentCapabilityResult result(
      EnvironmentCapabilityExecutionRequest request, boolean error, String code, String text) {
    String details = "{}".equals(code) ? code : "{\"code\":\"" + code + "\"}";
    return new EnvironmentCapabilityResult(
        request.call().id(), List.of(new TextResultContent(text)), error, details);
  }

  @FunctionalInterface
  private interface Invocation {
    void invoke(
        EnvironmentCapabilityExecutionRequest request,
        EnvironmentCapabilityExecutionListener listener);
  }

  private static final class FakeTransport implements EnvironmentCapabilityTransport {
    private final Invocation invocation;
    private EnvironmentId environmentId;
    private EnvironmentCapabilityExecutionRequest request;
    private final FakeHandle handle = new FakeHandle();

    private FakeTransport(Invocation invocation) {
      this.invocation = invocation;
    }

    @Override
    public EnvironmentCapabilityExecutionHandle invoke(
        EnvironmentId environmentId,
        EnvironmentCapabilityExecutionRequest request,
        EnvironmentCapabilityExecutionListener listener) {
      this.environmentId = environmentId;
      this.request = request;
      invocation.invoke(request, listener);
      return handle;
    }

    @Override
    public EnvironmentCapabilityExecutionHandle attach(
        EnvironmentId environmentId,
        UUID invocationId,
        EnvironmentCapabilityExecutionListener listener) {
      throw new UnsupportedOperationException();
    }
  }

  private static final class FakeHandle implements EnvironmentCapabilityExecutionHandle {
    private EnvironmentCapabilityTerminationCause terminationCause;

    @Override
    public void cancel() {}

    @Override
    public boolean isCancelled() {
      return terminationCause != null;
    }

    @Override
    public void terminate(EnvironmentCapabilityTerminationCause cause) {
      terminationCause = cause;
    }

    @Override
    public Duration terminalDeliveryGrace() {
      return Duration.ZERO;
    }
  }
}
