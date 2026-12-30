package fun.fengwk.kkstudio.chatspace;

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
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionErrorCode;
import fun.fengwk.kkstudio.platform.daemon.protocol.PluginTransfer;
import fun.fengwk.kkstudio.platform.harness.access.ExecutionLookup.Execution;
import fun.fengwk.kkstudio.platform.harness.access.WorkspaceMode;
import fun.fengwk.kkstudio.platform.orchestration.ExecutionOperations.Operation;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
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
          UUID.randomUUID(),
          UUID.randomUUID(),
          UUID.randomUUID(),
          UUID.randomUUID(),
          UUID.randomUUID(),
          UUID.randomUUID(),
          UUID.randomUUID(),
          "/work",
          null);

  @Test
  void exposesTheFiveContractOperationNames() {
    assertEquals("session.create", create.name());
    assertEquals("thread.branch", branch.name());
    assertEquals("thread.send", send.name());
    assertEquals("thread.stop", stop.name());
    assertEquals("thread.wait", wait.name());
  }

  @Test
  void rejectsMalformedFlagShapesBeforeService() {
    UUID key = UUID.randomUUID();
    UUID id = UUID.randomUUID();
    List<Operation> operations = List.of(create, branch, send, stop, wait);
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
    List<String> badHeadValue = new ArrayList<>(branchBase(key, id, "--head"));
    badHeadValue.set(badHeadValue.size() - 1, "yes");
    assertInvalid(branch, badHeadValue);
    assertInvalid(
        branch, concat(branchBase(key, id, "--head"), List.of("--use-current-files", "false")));
    assertInvalid(
        branch, concat(branchBase(key, id, "--head"), List.of("--use-current-files", "true")));
    assertInvalid(create, concat(sessionArgs(key, id), List.of("--cwd", "/tmp", "--cwd", "/var")));
    assertInvalid(
        branch,
        List.of(
            "--key",
            key.toString(),
            "--thread",
            id.toString(),
            "--agent",
            id.toString(),
            "--title",
            "t",
            "--message",
            "m"));
    assertInvalid(branch, concat(branchBase(key, id, "--head"), List.of("--entry", id.toString())));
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
    assertInvalid(stop, List.of("--key", key.toString(), "--thread", id.toString()));
    assertInvalid(wait, List.of("--thread", id.toString(), "--sequence", "0"));
    assertInvalid(wait, List.of("--thread", id.toString(), "--sequence", "-1"));
    assertInvalid(wait, List.of("--thread", id.toString(), "--sequence", "01"));
    assertInvalid(wait, List.of("--thread", id.toString(), "--sequence", "1", "--timeout", "-1"));
    assertInvalid(wait, List.of("--thread", id.toString(), "--sequence", "1", "--timeout", "16"));
    assertInvalid(wait, List.of("--thread", id.toString(), "--sequence", "1", "--timeout", "1.5"));
    assertInvalid(wait, List.of("--thread", id.toString(), "--sequence", "1", "--timeout", "05"));
    verifyNoInteractions(service);
  }

  @Test
  void acceptsTimeoutZeroFifteenAndPreservesCrLfTabInMessages() {
    UUID key = UUID.randomUUID();
    UUID agent = UUID.randomUUID();
    UUID env = UUID.randomUUID();
    String message = "first\r\nsecond\n\tthird\t";
    when(service.sessionCreate(any(), any())).thenReturn(Map.of("ok", true));

    List<String> validCreate =
        List.of(
            "--key",
            key.toString(),
            "--agent",
            agent.toString(),
            "--environment",
            env.toString(),
            "--title",
            "Title",
            "--message",
            message,
            "--workspace-mode",
            "EXISTING",
            "--cwd",
            "/abs/path");
    assertTrue(create.execute(execution, validCreate).hasResultJson());
    verify(service)
        .sessionCreate(
            execution,
            new ChatSpaceDelegationService.SessionCreate(
                key, agent, env, "Title", message, WorkspaceMode.EXISTING, "/abs/path"));

    when(service.threadWait(eq(execution), any(), any())).thenReturn(Map.of("status", "QUEUED"));
    for (String timeout : List.of("0", "15")) {
      var waitResult =
          wait.execute(
              execution,
              List.of("--thread", agent.toString(), "--sequence", "42", "--timeout", timeout));
      assertTrue(waitResult.hasResultJson());
    }
    verify(service)
        .threadWait(eq(execution), eq(new ChatSpaceDelegationService.Wait(agent, 42L, 0L)), any());
    verify(service)
        .threadWait(eq(execution), eq(new ChatSpaceDelegationService.Wait(agent, 42L, 15L)), any());
  }

  @Test
  void mapsDomainAndArgumentFailuresToContractErrorCodes() {
    UUID key = UUID.randomUUID();
    List<String> args = sessionArgs(key, UUID.randomUUID());
    doThrow(DomainException.forbidden("X", "no")).when(service).sessionCreate(any(), any());
    assertEquals(
        ExecutionErrorCode.EXECUTION_FORBIDDEN, create.execute(execution, args).getErrorCode());

    doThrow(DomainException.unavailable("X", "later")).when(service).sessionCreate(any(), any());
    assertEquals(
        ExecutionErrorCode.EXECUTION_UNAVAILABLE, create.execute(execution, args).getErrorCode());

    doThrow(DomainException.validation("title", "bad")).when(service).sessionCreate(any(), any());
    assertEquals(
        ExecutionErrorCode.EXECUTION_INVALID_ARGUMENTS,
        create.execute(execution, args).getErrorCode());

    PluginTransfer transfer = PluginTransfer.getDefaultInstance();
    var pluginRejected =
        create.execute(
            execution,
            List.of("--key", key.toString()),
            "op",
            UUID.randomUUID(),
            transfer,
            () -> true);
    assertEquals(ExecutionErrorCode.EXECUTION_INVALID_ARGUMENTS, pluginRejected.getErrorCode());
  }

  private void assertInvalid(Operation operation, List<String> args) {
    assertEquals(
        ExecutionErrorCode.EXECUTION_INVALID_ARGUMENTS,
        operation.execute(execution, args).getErrorCode(),
        args.toString());
  }

  private static List<String> sessionArgs(UUID key, UUID agent) {
    return new ArrayList<>(
        List.of(
            "--key",
            key.toString(),
            "--agent",
            agent.toString(),
            "--environment",
            UUID.randomUUID().toString(),
            "--title",
            "t",
            "--message",
            "m",
            "--workspace-mode",
            "MANAGED"));
  }

  private static List<String> branchBase(UUID key, UUID thread, String cutFlag) {
    return new ArrayList<>(
        List.of(
            "--key",
            key.toString(),
            "--thread",
            thread.toString(),
            "--agent",
            UUID.randomUUID().toString(),
            "--title",
            "t",
            "--message",
            "m",
            cutFlag,
            UUID.randomUUID().toString()));
  }

  private static List<String> sendBase(UUID key, UUID thread, List<String> mode) {
    List<String> base =
        new ArrayList<>(
            List.of("--key", key.toString(), "--thread", thread.toString(), "--message", "m"));
    base.addAll(mode);
    return base;
  }

  private static List<String> concat(List<String> first, List<String> second) {
    List<String> joined = new ArrayList<>(first);
    joined.addAll(second);
    return joined;
  }
}
