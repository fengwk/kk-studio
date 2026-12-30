package fun.fengwk.kkstudio.studio;

import static fun.fengwk.kkstudio.studio.ChatSpaceTestIds.nextId;
import static fun.fengwk.kkstudio.studio.ExecutionTestRequests.admitted;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionCall;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionErrorCode;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionIdentity;
import fun.fengwk.kkstudio.platform.daemon.protocol.PluginTransfer;
import fun.fengwk.kkstudio.platform.harness.access.ExecutionLookup.Execution;
import fun.fengwk.kkstudio.platform.harness.access.WorkspaceMode;
import fun.fengwk.kkstudio.platform.orchestration.ExecutionOperations;
import fun.fengwk.kkstudio.platform.orchestration.ExecutionOperations.ExecutionRequest;
import fun.fengwk.kkstudio.platform.orchestration.ExecutionOperations.Operation;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

class ChatSpaceDelegationOperationTest {
  private static final ObjectMapper JSON = new ObjectMapper();

  private final ChatSpaceDelegationService service = mock(ChatSpaceDelegationService.class);
  private final ExecutionSessionCreateOperation create =
      new ExecutionSessionCreateOperation(service, JSON);
  private final ExecutionThreadBranchOperation branch =
      new ExecutionThreadBranchOperation(service, JSON);
  private final ExecutionThreadSendOperation send = new ExecutionThreadSendOperation(service, JSON);
  private final ExecutionThreadStopOperation stop = new ExecutionThreadStopOperation(service, JSON);
  private final ExecutionThreadWaitOperation wait = new ExecutionThreadWaitOperation(service, JSON);

  private final Execution execution =
      new Execution(
          nextId(), nextId(), nextId(), nextId(), nextId(), nextId(), nextId(), "/work", nextId());

  private final ExecutionSessionForkOperation fork =
      new ExecutionSessionForkOperation(service, JSON);

  @Test
  void exposesContractOperationNames() {
    assertEquals("session.fork", fork.name());

    assertEquals("session.create", create.name());
    assertEquals("thread.branch", branch.name());
    assertEquals("thread.send", send.name());
    assertEquals("thread.stop", stop.name());
    assertEquals("thread.wait", wait.name());
  }

  @Test
  void rejectsExpiredDelegationBeforeParsingMalformedFlags() {
    var request =
        new ExecutionRequest(execution, nextId(), List.of("--key"), null, null, () -> false);
    for (Operation operation : List.of(create, fork, branch, send, stop, wait)) {
      assertEquals(
          ExecutionErrorCode.EXECUTION_FORBIDDEN, operation.execute(request).getErrorCode());
    }
    verifyNoInteractions(service);
  }

  @Test
  void rejectsMalformedFlagShapesBeforeService() {
    UUID key = UUID.randomUUID();
    Long id = nextId();
    List<Operation> operations = List.of(create, fork, branch, send, stop, wait);
    for (Operation operation : operations) {
      List<List<String>> bad =
          List.of(
              List.of("--key"),
              List.of("positional", "value"),
              List.of("--unknown", id.toString()),
              List.of("--key=" + key, "x"),
              List.of("--key", key.toString().toUpperCase()));
      for (List<String> args : bad) {
        assertInvalid(operation, args);
      }
    }
    verifyNoInteractions(service);

    assertInvalid(create, List.of("--key", key.toString()));
    assertInvalid(
        create,
        List.of(
            "--key", key.toString(),
            "--agent", id.toString(),
            "--environment", id.toString(),
            "--title", "t",
            "--message", "m"));
    List<String> badMode = new ArrayList<>(sessionArgs(key, id));
    badMode.set(badMode.size() - 1, "UNKNOWN");
    assertInvalid(create, badMode);
    List<String> badHeadValue = new ArrayList<>(branchBase(key, id, "--at"));
    badHeadValue.set(badHeadValue.size() - 1, "yes");
    assertInvalid(branch, badHeadValue);
    assertInvalid(
        branch, concat(branchBase(key, id, "--at"), List.of("--use-current-files", "false")));
    assertInvalid(
        branch, concat(branchBase(key, id, "--at"), List.of("--use-current-files", "true")));
    assertInvalid(create, concat(sessionArgs(key, id), List.of("--cwd", "/tmp", "--cwd", "/var")));
    assertInvalid(
        branch,
        List.of(
            id.toString(),
            "--key",
            key.toString(),
            "--agent",
            id.toString(),
            "--title",
            "t",
            "--message",
            "m"));
    assertInvalid(branch, concat(branchBase(key, id, "--at"), List.of("--entry", id.toString())));
    assertInvalid(send, sendBase(key, id, List.of("--head", id.toString())));
    assertInvalid(send, sendBase(key, id, List.of("--agent", id.toString())));
    assertInvalid(
        send,
        sendBase(
            key,
            id,
            List.of(
                "--head", id.toString(), "--agent", id.toString(), "--control", id.toString())));
    assertInvalid(
        send, sendBase(key, id, List.of("--control", id.toString(), "--agent", id.toString())));
    assertInvalid(stop, List.of(id.toString(), "--key", key.toString()));
    for (String malformed : List.of("0", "-1", "01", "9223372036854775808")) {
      assertInvalid(wait, List.of(malformed, "--key", key.toString()));
    }
    for (String timeout : List.of("-1", "16", "1.5", "05")) {
      assertInvalid(wait, List.of(id.toString(), "--key", key.toString(), "--timeout", timeout));
    }
    assertInvalid(send, sendBase(key, id, List.of("--control", "3", "--model", "4")));
    assertInvalid(send, sendBase(key, id, List.of("--control", "3", "--attachments", "1,,2")));
    assertInvalid(create, concat(sessionArgs(key, id), List.of("--message", "no")));

    verifyNoInteractions(service);
  }

  @Test
  void acceptsTimeoutZeroFifteenAndPreservesCrLfTabInMessages() {
    UUID key = UUID.randomUUID();
    Long agent = nextId();
    Long env = nextId();
    String message = "first\r\nsecond\n\tthird\t";
    when(service.sessionCreate(any(), any(), any())).thenReturn(Map.of("ok", true));

    List<String> validCreate =
        List.of(
            "--space",
            "31",
            "--key",
            key.toString(),
            "--agent",
            agent.toString(),
            "--environment",
            env.toString(),
            "--title",
            "Title",
            "--parent",
            "12",
            "--workspace-mode",
            "EXISTING",
            "--cwd",
            "/abs/path");
    assertTrue(create.execute(admitted(execution, validCreate)).hasResultJson());
    verify(service)
        .sessionCreate(
            eq(execution),
            eq(
                new ChatSpaceDelegationService.SessionCreate(
                    key, agent, env, "Title", 12L, WorkspaceMode.EXISTING, "/abs/path", 31L)),
            any());
    when(service.threadSend(any(), any(), any())).thenReturn(Map.of("ok", true));
    assertTrue(
        send.execute(
                admitted(
                    execution,
                    List.of(
                        "1",
                        "--key",
                        key.toString(),
                        "--head",
                        "2",
                        "--agent",
                        "3",
                        "--model",
                        "5",
                        "--message",
                        message,
                        "--attachments",
                        "6,7")))
            .hasResultJson());
    verify(service)
        .threadSend(
            eq(execution),
            eq(
                new ChatSpaceDelegationService.Send(
                    key, 1L, message, 2L, 3L, null, "5", List.of(6L, 7L))),
            any());
    when(service.sessionFork(any(), any(), any())).thenReturn(Map.of("ok", true));
    assertTrue(
        fork.execute(
                admitted(
                    execution,
                    List.of(
                        "1",
                        "--at",
                        "2",
                        "--title",
                        "Title",
                        "--environment",
                        "3",
                        "--parent",
                        "root",
                        "--workspace-mode",
                        "MANAGED",
                        "--key",
                        key.toString())))
            .hasResultJson());
    verify(service)
        .sessionFork(
            eq(execution),
            eq(
                new ChatSpaceDelegationService.SessionFork(
                    key, 1L, 2L, 3L, "Title", null, WorkspaceMode.MANAGED, null)),
            any());
    when(service.threadWait(eq(execution), any(), any())).thenReturn(Map.of("status", "QUEUED"));
    for (String timeout : List.of("0", "15")) {
      var waitResult =
          wait.execute(
              admitted(
                  execution,
                  List.of(agent.toString(), "--key", key.toString(), "--timeout", timeout)));
      assertTrue(waitResult.hasResultJson());
    }
    verify(service)
        .threadWait(eq(execution), eq(new ChatSpaceDelegationService.Wait(agent, key, 0L)), any());
    verify(service)
        .threadWait(eq(execution), eq(new ChatSpaceDelegationService.Wait(agent, key, 15L)), any());
  }

  @Test
  void mapsDomainAndArgumentFailuresToContractErrorCodes() {
    UUID key = UUID.randomUUID();
    List<String> args = sessionArgs(key, nextId());
    doThrow(DomainException.forbidden("X", "no")).when(service).sessionCreate(any(), any(), any());
    assertEquals(
        ExecutionErrorCode.EXECUTION_FORBIDDEN,
        create.execute(admitted(execution, args)).getErrorCode());

    doThrow(DomainException.unavailable("X", "private diagnostic"))
        .when(service)
        .sessionCreate(any(), any(), any());
    var unavailable = create.execute(admitted(execution, args));
    assertEquals(
        JSON.valueToTree(
            Map.of(
                "code", "UNAVAILABLE",
                "outcome", "UNKNOWN",
                "message",
                    "The result could not be confirmed. Check the current state before resending.",
                "key", key.toString())),
        JSON.readTree(unavailable.getResultJson()));

    doThrow(DomainException.validation("title", "bad"))
        .when(service)
        .sessionCreate(any(), any(), any());
    assertEquals(
        ExecutionErrorCode.EXECUTION_INVALID_ARGUMENTS,
        create.execute(admitted(execution, args)).getErrorCode());
  }

  @Test
  void rejectsPluginTransferBeforeDelegation() {
    var handler =
        new ExecutionOperations(
            ExecutionTestRequests.grants("COLLABORATE"),
            id -> Optional.of(execution),
            List.of(create));
    var call =
        ExecutionCall.newBuilder()
            .setOperation(create.name())
            .setExecution(
                ExecutionIdentity.newBuilder()
                    .setExecutionId(nextId())
                    .setControlId(execution.controlId())
                    .setCwd(execution.cwd()))
            .addAllArgs(sessionArgs(UUID.randomUUID(), nextId()))
            .setPluginTransfer(PluginTransfer.getDefaultInstance())
            .build();
    var pluginRejected = handler.handle(EnvironmentId.of(execution.environment()), "op", call);
    verifyNoInteractions(service);
    assertEquals(ExecutionErrorCode.EXECUTION_INVALID_ARGUMENTS, pluginRejected.getErrorCode());
  }

  private void assertInvalid(Operation operation, List<String> args) {
    assertEquals(
        ExecutionErrorCode.EXECUTION_INVALID_ARGUMENTS,
        operation.execute(admitted(execution, args)).getErrorCode(),
        args.toString());
  }

  private static List<String> sessionArgs(UUID key, Long agent) {
    return new ArrayList<>(
        List.of(
            "--key",
            key.toString(),
            "--agent",
            agent.toString(),
            "--environment",
            nextId().toString(),
            "--title",
            "t",
            "--workspace-mode",
            "MANAGED"));
  }

  private static List<String> branchBase(UUID key, Long thread, String cutFlag) {
    return new ArrayList<>(
        List.of(
            thread.toString(),
            "--key",
            key.toString(),
            "--name",
            "t",
            "--message",
            "m",
            cutFlag,
            nextId().toString()));
  }

  private static List<String> sendBase(UUID key, Long thread, List<String> mode) {
    List<String> base =
        new ArrayList<>(List.of(thread.toString(), "--key", key.toString(), "--message", "m"));
    base.addAll(mode);
    return base;
  }

  private static List<String> concat(List<String> first, List<String> second) {
    List<String> joined = new ArrayList<>(first);
    joined.addAll(second);
    return joined;
  }
}
