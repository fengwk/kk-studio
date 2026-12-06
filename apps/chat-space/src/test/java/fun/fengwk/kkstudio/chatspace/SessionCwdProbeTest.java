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

  // The probe needs only structured directory details, not the returned listing.
  @Test
  void validProbeUsesFixedReadAndNeverReturnsDirectoryEntries() throws Exception {
    FakeTransport transport =
        new FakeTransport(
            (request, listener) ->
                listener.onComplete(
                    result(request, false, "{\"kind\":\"directory\"}", "a-secret-file.txt")));

    SessionCwdProbe.Outcome outcome = new SessionCwdProbe(transport).probe(ENVIRONMENT_ID, CWD);

    assertEquals(SessionCwdProbe.Outcome.VALID, outcome);
    assertEquals(ENVIRONMENT_ID, transport.environmentId);
    assertEquals(EnvironmentCapabilityIds.FS_READ, transport.request.descriptor().id());
    assertEquals(Duration.ofSeconds(15), transport.request.timeout());
    assertEquals("720P", transport.request.imageInputTier());
    JsonNode arguments = JsonValues.readTree(transport.request.call().argumentsJson());
    assertEquals(2, arguments.size());
    assertEquals(CWD, arguments.get("path").stringValue());
    assertEquals(1, arguments.get("limit").intValue());
  }

  // A successful file read cannot pass cwd validation, even if its text looks like a listing.
  @Test
  void successfulReadWithoutDirectoryKindIsInvalid() throws Exception {
    String path = CWD + "/README.txt";
    for (String details : List.of("{}", "{\"kind\":\"file\"}", "{\"kind\":1}")) {
      FakeTransport transport =
          new FakeTransport(
              (request, listener) ->
                  listener.onComplete(result(request, false, details, "kind: directory")));
      assertEquals(
          SessionCwdProbe.Outcome.INVALID_CWD,
          new SessionCwdProbe(transport).probe(ENVIRONMENT_ID, path));
    }
  }

  @Test
  void missingAndNonDirectoryPathsAreReportedAsInvalidWithoutDaemonText() throws Exception {
    for (String code : List.of("NOT_FOUND", "INVALID_ARGUMENT")) {
      FakeTransport transport =
          new FakeTransport(
              (request, listener) ->
                  listener.onComplete(
                      result(request, true, "{\"code\":\"" + code + "\"}", "raw daemon detail")));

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
                listener.onComplete(
                    result(request, true, "{\"code\":\"PERMISSION_DENIED\"}", "private")));
    assertEquals(
        SessionCwdProbe.Outcome.FAILED, new SessionCwdProbe(failed).probe(ENVIRONMENT_ID, CWD));
  }

  // The probe accepts host-native absolute paths but rejects relative paths before transport.
  @Test
  void windowsAbsolutePathIsAcceptedAndNullOrNonabsolutePathsAreRejectedLocally() throws Exception {
    FakeTransport transport =
        new FakeTransport(
            (request, listener) ->
                listener.onComplete(result(request, false, "{\"kind\":\"directory\"}", "ignored")));

    assertEquals(
        SessionCwdProbe.Outcome.VALID,
        new SessionCwdProbe(transport).probe(ENVIRONMENT_ID, "C:\\work\\space"));
    JsonNode arguments = JsonValues.readTree(transport.request.call().argumentsJson());
    assertEquals("C:\\work\\space", arguments.get("path").stringValue());

    FakeTransport unused = new FakeTransport((request, listener) -> {});
    SessionCwdProbe probe = new SessionCwdProbe(unused);
    assertEquals(SessionCwdProbe.Outcome.INVALID_CWD, probe.probe(ENVIRONMENT_ID, null));
    assertEquals(SessionCwdProbe.Outcome.INVALID_CWD, probe.probe(ENVIRONMENT_ID, "relative"));
    assertNull(unused.request);
    assertThrows(NullPointerException.class, () -> probe.probe(null, CWD));
  }

  // A missing handle or an uncorrelated result cannot confirm that the directory exists.
  @Test
  void invocationFailuresNullHandlesAndUnexpectedTerminalResultsFail() throws Exception {
    FakeTransport invocationFailure =
        new FakeTransport(
            (request, listener) -> {
              throw new IllegalStateException("private transport diagnostic");
            });
    assertEquals(
        SessionCwdProbe.Outcome.FAILED,
        new SessionCwdProbe(invocationFailure).probe(ENVIRONMENT_ID, CWD));

    FakeTransport nullHandle = new FakeTransport((request, listener) -> {}, null);
    assertEquals(
        SessionCwdProbe.Outcome.FAILED, new SessionCwdProbe(nullHandle).probe(ENVIRONMENT_ID, CWD));

    FakeTransport nullResult = new FakeTransport((request, listener) -> listener.onComplete(null));
    assertEquals(
        SessionCwdProbe.Outcome.FAILED, new SessionCwdProbe(nullResult).probe(ENVIRONMENT_ID, CWD));

    FakeTransport mismatchedResult =
        new FakeTransport(
            (request, listener) ->
                listener.onComplete(
                    new EnvironmentCapabilityResult("different-call-id", List.of(), false, "{}")));
    assertEquals(
        SessionCwdProbe.Outcome.FAILED,
        new SessionCwdProbe(mismatchedResult).probe(ENVIRONMENT_ID, CWD));
  }

  // Only recognized transport and directory errors have a specific public outcome.
  @Test
  void classifiesListenerFailuresAndMalformedOrUnrecognizedErrorDetails() throws Exception {
    FakeTransport asynchronousOffline =
        new FakeTransport(
            (request, listener) ->
                listener.onError(
                    new EnvironmentCapabilityUnavailableException("private diagnostic")));
    assertEquals(
        SessionCwdProbe.Outcome.OFFLINE,
        new SessionCwdProbe(asynchronousOffline).probe(ENVIRONMENT_ID, CWD));

    FakeTransport asynchronousFailure =
        new FakeTransport(
            (request, listener) -> listener.onError(new IllegalStateException("private")));
    assertEquals(
        SessionCwdProbe.Outcome.FAILED,
        new SessionCwdProbe(asynchronousFailure).probe(ENVIRONMENT_ID, CWD));

    for (String details :
        List.of("{}", "{\"code\":1}", "{", "{\"kind\":\"directory\"}", "{\"code\":\"DENIED\"}")) {
      FakeTransport transport =
          new FakeTransport(
              (request, listener) ->
                  listener.onComplete(
                      new EnvironmentCapabilityResult(
                          request.call().id(), List.of(), true, details)));
      assertEquals(
          SessionCwdProbe.Outcome.FAILED,
          new SessionCwdProbe(transport).probe(ENVIRONMENT_ID, CWD));
    }
  }

  // A transport that never completes must be cancelled at the probe's own deadline.
  @Test
  void timedOutProbeTerminatesItsRemoteCall() throws Exception {
    FakeTransport transport = new FakeTransport((request, listener) -> {});

    assertEquals(
        SessionCwdProbe.Outcome.FAILED, new SessionCwdProbe(transport).probe(ENVIRONMENT_ID, CWD));
    assertEquals(
        EnvironmentCapabilityTerminationCause.TIMED_OUT, transport.handle.terminationCause);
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
      EnvironmentCapabilityExecutionRequest request, boolean error, String details, String text) {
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
    private final FakeHandle handle;

    private FakeTransport(Invocation invocation) {
      this(invocation, new FakeHandle());
    }

    private FakeTransport(Invocation invocation, FakeHandle handle) {
      this.invocation = invocation;
      this.handle = handle;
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
