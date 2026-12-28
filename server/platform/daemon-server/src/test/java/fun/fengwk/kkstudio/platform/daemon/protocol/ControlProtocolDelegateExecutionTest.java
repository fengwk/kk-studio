package fun.fengwk.kkstudio.platform.daemon.protocol;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

import java.util.List;

class ControlProtocolDelegateExecutionTest {
  private static final String ID1 = "11111111-1111-4111-8111-111111111111";
  private static final String ID2 = "22222222-2222-4222-8222-222222222222";
  private static final String ID3 = "33333333-3333-4333-8333-333333333333";
  private static final String ID4 = "44444444-4444-4444-8444-444444444444";

  @Test
  void acceptsCanonicalDelegateAndWorkspaceArguments() {
    assertValid("workspace.inspect", "--thread", ID1);
    assertValid("workspace.checkpoint", "--entry", ID2, "--thread", ID1);
    assertValid("workspace.diff", "--thread", ID1, "--from", ID2, "--to", ID3);
    assertValid(
        "session.create",
        "--key",
        ID1,
        "--agent",
        ID2,
        "--environment",
        ID3,
        "--title",
        "Task",
        "--message",
        "line one\nline two",
        "--workspace-mode",
        "MANAGED");
    assertValid(
        "session.create",
        "--key",
        ID1,
        "--agent",
        ID2,
        "--environment",
        ID3,
        "--title",
        "Task",
        "--message",
        "body",
        "--workspace-mode",
        "EXISTING",
        "--cwd",
        "C:\\work");
    assertValid(
        "session.create",
        "--key",
        ID1,
        "--agent",
        ID2,
        "--environment",
        ID3,
        "--title",
        "Task",
        "--message",
        "body",
        "--cwd",
        "/work",
        "--workspace-mode",
        "EXISTING");
    assertValid(
        "thread.branch",
        "--key",
        ID1,
        "--thread",
        ID2,
        "--agent",
        ID3,
        "--title",
        "T",
        "--message",
        "M",
        "--head",
        ID4);
    assertValid(
        "thread.branch",
        "--key",
        ID1,
        "--thread",
        ID2,
        "--agent",
        ID3,
        "--title",
        "T",
        "--message",
        "M",
        "--entry",
        ID4);
    assertValid(
        "thread.send",
        "--key",
        ID1,
        "--thread",
        ID2,
        "--message",
        "M",
        "--head",
        ID3,
        "--agent",
        ID4);
    assertValid("thread.send", "--key", ID1, "--thread", ID2, "--message", "M", "--control", ID3);
    assertValid("thread.stop", "--key", ID1, "--thread", ID2, "--control", ID3);
    assertValid("thread.wait", "--thread", ID1, "--sequence", "1");
    assertValid("thread.wait", "--thread", ID1, "--sequence", "4", "--timeout", "0");
    assertValid("thread.wait", "--thread", ID1, "--sequence", "4", "--timeout", "15");
    assertValid(
        "thread.send", "--key", ID1, "--thread", ID2, "--message", "a\r\n\tb\n", "--control", ID3);
  }

  @Test
  void rejectsMalformedOrAmbiguousDelegateArguments() {
    List<List<String>> invalid =
        List.of(
            List.of("workspace.inspect", "--thread", "bad"),
            List.of("workspace.inspect", "--thread", ID1, "--thread", ID1),
            List.of("workspace.checkpoint", "--thread", ID1),
            List.of("workspace.diff", "--thread", ID1, "--from", ID2),
            List.of(
                "session.create",
                "--key",
                ID1,
                "--agent",
                ID2,
                "--environment",
                ID3,
                "--title",
                "T",
                "--message",
                "M"),
            List.of(
                "session.create",
                "--key",
                ID1,
                "--agent",
                ID2,
                "--environment",
                ID3,
                "--title",
                "T",
                "--message",
                "M",
                "--cwd",
                "/work"),
            List.of(
                "session.create",
                "--key",
                ID1,
                "--agent",
                ID2,
                "--environment",
                ID3,
                "--title",
                "T",
                "--message",
                "M",
                "--workspace-mode",
                "managed"),
            List.of(
                "session.create",
                "--key",
                ID1,
                "--agent",
                ID2,
                "--environment",
                ID3,
                "--title",
                "T",
                "--message",
                "M",
                "--workspace-mode",
                "OTHER"),
            List.of(
                "session.create",
                "--key",
                ID1,
                "--agent",
                ID2,
                "--environment",
                ID3,
                "--title",
                "T",
                "--message",
                "M",
                "--workspace-mode",
                ""),
            List.of(
                "session.create",
                "--key",
                ID1,
                "--agent",
                ID2,
                "--environment",
                ID3,
                "--title",
                "T",
                "--message",
                "M",
                "--workspace-mode",
                "MANAGED",
                "--cwd",
                "/work"),
            List.of(
                "session.create",
                "--key",
                ID1,
                "--agent",
                ID2,
                "--environment",
                ID3,
                "--title",
                "T",
                "--message",
                "M",
                "--workspace-mode",
                "MANAGED",
                "--cwd",
                ""),
            List.of(
                "session.create",
                "--key",
                ID1,
                "--agent",
                ID2,
                "--environment",
                ID3,
                "--title",
                "T",
                "--message",
                "M",
                "--workspace-mode",
                "EXISTING"),
            List.of(
                "session.create",
                "--key",
                ID1,
                "--agent",
                ID2,
                "--environment",
                ID3,
                "--title",
                "T",
                "--message",
                "M",
                "--workspace-mode",
                "EXISTING",
                "--cwd",
                "relative"),
            List.of(
                "session.create",
                "--key",
                ID1,
                "--agent",
                ID2,
                "--environment",
                ID3,
                "--title",
                " ",
                "--message",
                "M",
                "--workspace-mode",
                "MANAGED"),
            List.of(
                "session.create",
                "--key",
                ID1,
                "--agent",
                ID2,
                "--environment",
                ID3,
                "--title",
                "T",
                "--message",
                "M",
                "--workspace-mode",
                "MANAGED",
                "--head",
                ID4),
            List.of(
                "thread.branch",
                "--key",
                ID1,
                "--thread",
                ID2,
                "--agent",
                ID3,
                "--title",
                "T",
                "--message",
                "M",
                "--head",
                ID4,
                "--use-current-files",
                "true"),
            List.of(
                "thread.branch",
                "--key",
                ID1,
                "--thread",
                ID2,
                "--agent",
                ID3,
                "--title",
                "T",
                "--message",
                "M",
                "--entry",
                ID4,
                "--use-current-files",
                "true"),
            List.of(
                "thread.branch",
                "--key",
                ID1,
                "--thread",
                ID2,
                "--agent",
                ID3,
                "--title",
                "T",
                "--message",
                "M",
                "--head",
                ID4,
                "--use-current-files",
                "false"),
            List.of(
                "thread.branch",
                "--key",
                ID1,
                "--thread",
                ID2,
                "--agent",
                ID3,
                "--title",
                "T",
                "--message",
                "M",
                "--use-current-files",
                "true"),
            List.of(
                "thread.branch",
                "--key",
                ID1,
                "--thread",
                ID2,
                "--agent",
                ID3,
                "--title",
                "T",
                "--message",
                "M",
                "--head",
                ID4,
                "--use-current-files"),
            List.of(
                "thread.branch",
                "--key",
                ID1,
                "--thread",
                ID2,
                "--agent",
                ID3,
                "--title",
                "T",
                "--message",
                "M",
                "--head",
                ID1,
                "--entry",
                ID2),
            List.of("thread.send", "--key", ID1, "--thread", ID2, "--message", "M", "--head", ID3),
            List.of(
                "thread.send",
                "--key",
                ID1,
                "--thread",
                ID2,
                "--message",
                "M",
                "--control",
                ID3,
                "--agent",
                ID4),
            List.of("thread.stop", "--key", ID1, "--thread", ID2),
            List.of("thread.wait", "--thread", ID1, "--sequence", "-1"),
            List.of("thread.wait", "--thread", ID1, "--sequence", "0"),
            List.of("thread.wait", "--thread", ID1, "--sequence", "1", "--timeout", "16"),
            List.of("thread.wait", "--thread", ID1, "--sequence", "1", "--timeout", "-1"),
            List.of(
                "session.create",
                "--key",
                ID1,
                "--agent",
                ID2,
                "--environment",
                ID3,
                "--title",
                "a\nb",
                "--message",
                "M",
                "--workspace-mode",
                "MANAGED"),
            List.of(
                "thread.branch",
                "--key",
                ID1,
                "--thread",
                ID2,
                "--agent",
                ID3,
                "--title",
                "T",
                "--message",
                "M",
                "--head",
                ID4 + "\t"),
            List.of("thread.wait", "--thread", ID1, "--sequence", "1", "--entry", ID2));
    for (List<String> entry : invalid) {
      String operation = entry.getFirst();
      String[] args = entry.subList(1, entry.size()).toArray(String[]::new);
      Envelope envelope = call(operation, args);
      assertThrows(
          ControlProtocolException.class,
          () -> ControlProtocolValidator.validate(envelope),
          operation + " " + entry);
    }
  }

  private static void assertValid(String operation, String... args) {
    Envelope envelope = call(operation, args);
    assertDoesNotThrow(
        () ->
            ControlProtocolValidator.validate(
                ControlProtocolCodec.decodeBinary(ControlProtocolCodec.encodeBinary(envelope))));
  }

  private static Envelope call(String operation, String... args) {
    return Envelope.newBuilder()
        .setMessageType(MessageType.EXECUTION_CALL)
        .setEnvironmentId(ControlProtocolFixtures.ENVIRONMENT_ID)
        .setInvocationId(ControlProtocolFixtures.INVOCATION_ID)
        .setExecutionCall(
            ExecutionCall.newBuilder()
                .setExecution(
                    ExecutionIdentity.newBuilder()
                        .setExecutionId(ControlProtocolFixtures.EXECUTION_ID)
                        .setControlId(ControlProtocolFixtures.CONTROL_ID)
                        .setCwd(ControlProtocolFixtures.CWD))
                .setOperation(operation)
                .addAllArgs(List.of(args)))
        .build();
  }
}
