package fun.fengwk.kkstudio.platform.daemon.protocol;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

import java.util.List;

class ControlProtocolDelegateExecutionTest {
  private static final String ID = "9007199254740993";
  private static final String OTHER = "9223372036854775807";
  private static final String KEY = "11111111-1111-4111-8111-111111111111";

  @Test
  void acceptsSubjectFirstArgumentsAndWriteKeys() {
    var invocations =
        List.of(
            call("space.list"),
            call("user.show"),
            call("space.list", "topics", "--limit", "20"),
            call("workspace.inspect"),
            call("workspace.inspect", ID),
            call("workspace.checkpoint", "--entry", OTHER),
            call("workspace.diff", ID, "--to", OTHER, "--from", "4"),
            call(
                "session.create",
                "--agent",
                ID,
                "--environment",
                "4",
                "--key",
                KEY,
                "--title",
                "Title",
                "--workspace-mode",
                "MANAGED",
                "--parent",
                "root"),
            call(
                "session.fork",
                ID,
                "--at",
                OTHER,
                "--environment",
                "4",
                "--key",
                KEY,
                "--title",
                "Title",
                "--workspace-mode",
                "EXISTING",
                "--cwd",
                "C:\\work"),
            call(
                "thread.branch",
                ID,
                "--at",
                OTHER,
                "--name",
                "Alternative",
                "--key",
                KEY,
                "--message",
                "a\r\nb\tc"),
            call("thread.send", ID, "--key", KEY, "--message", "--literal", "--control", OTHER),
            call(
                "thread.send",
                ID,
                "--key",
                KEY,
                "--message",
                "a\nb",
                "--head",
                OTHER,
                "--agent",
                "4",
                "--attachments",
                "1,2"),
            call("thread.stop", ID, "--key", KEY, "--control", OTHER),
            call("thread.wait", ID, "--key", KEY, "--timeout", "0"),
            call("thread.interactions", "--cursor", "0:1"),
            call("thread.interactions", ID, "--cursor", "1234:101"),
            call("thread.wait", ID, "--key", KEY, "--timeout", "15"),
            call("thread.approve", ID, "--interaction", OTHER, "--key", KEY),
            call(
                "thread.answer",
                ID,
                "--interaction",
                OTHER,
                "--key",
                KEY,
                "--answers",
                "{\"answers\":[]}"),
            call(
                "thread.answer",
                ID,
                "--answers",
                "{\"answers\":{}}",
                "--key",
                KEY,
                "--interaction",
                OTHER),
            call("schedule.modify", ID, "--expect-version", "0", "--message", "a\nb"));
    for (Envelope envelope : invocations) {
      assertEquals(
          envelope, ControlProtocolCodec.decodeBinary(ControlProtocolCodec.encodeBinary(envelope)));
    }
  }

  @Test
  void rejectsLegacyNamesAndMalformedOrAmbiguousArguments() {
    var invocations =
        List.of(
            call("env.list"),
            call("session.history"),
            call("thread.execute-unregistered"),
            call("space.show", "--json"),
            call("space.list", "--from", ID),
            call("user.info"),
            call("user.list"),
            call("user.inspect", ID),
            call("user.find", "name"),
            call("user.show", ID),
            call("user.show", "--limit", "20"),
            call("space.list", "root"),
            call("space.find", "example", "--in", "root"),
            call("workspace.inspect", "--thread", ID),
            call("workspace.inspect", KEY),
            call("workspace.inspect", "01"),
            call("workspace.inspect", "9223372036854775808"),
            call("workspace.checkpoint", ID, "--entry", OTHER, "--entry", "4"),
            call("workspace.checkpoint", ID),
            call("workspace.diff", ID, "--from", OTHER),
            call("workspace.diff", ID, "--from", OTHER, "--to", "4", "extra"),
            call(
                "session.create",
                "--agent",
                ID,
                "--environment",
                "4",
                "--title",
                "T",
                "--workspace-mode",
                "MANAGED"),
            call(
                "session.create",
                "--agent",
                KEY,
                "--environment",
                "4",
                "--key",
                KEY,
                "--title",
                "T",
                "--workspace-mode",
                "MANAGED"),
            call(
                "session.create",
                "--agent",
                ID,
                "--environment",
                "4",
                "--key",
                KEY,
                "--title",
                " ",
                "--workspace-mode",
                "MANAGED"),
            call(
                "session.create",
                "--agent",
                ID,
                "--environment",
                "4",
                "--key",
                KEY,
                "--title",
                "T",
                "--workspace-mode",
                "MANAGED",
                "--message",
                "legacy"),
            call(
                "session.create",
                "--agent",
                ID,
                "--environment",
                "4",
                "--key",
                KEY,
                "--title",
                "T",
                "--workspace-mode",
                "MANAGED",
                "--cwd",
                "/work"),
            call(
                "session.create",
                "--agent",
                ID,
                "--environment",
                "4",
                "--key",
                KEY,
                "--title",
                "T",
                "--workspace-mode",
                "EXISTING"),
            call(
                "session.create",
                "--agent",
                ID,
                "--environment",
                "4",
                "--key",
                KEY,
                "--title",
                "T",
                "--workspace-mode",
                "EXISTING",
                "--cwd",
                "relative"),
            call("thread.branch", ID, "--at", OTHER, "--name", "Name", "--key", KEY),
            call(
                "thread.branch",
                ID,
                "--entry",
                OTHER,
                "--name",
                "Name",
                "--key",
                KEY,
                "--message",
                "M"),
            call("thread.send", ID, "--key", KEY, "--message", "M", "--head", OTHER),
            call(
                "thread.send",
                ID,
                "--key",
                KEY,
                "--message",
                "M",
                "--head",
                OTHER,
                "--agent",
                "4",
                "--control",
                OTHER),
            call("thread.send", ID, "--key", KEY, "--message", "a\nb\u0000c", "--control", OTHER),
            call("thread.stop", ID, "--key", KEY),
            call("thread.wait", "--thread", ID, "--sequence", "1"),
            call("thread.wait", ID, "--key", KEY, "--timeout", "-1"),
            call("thread.wait", ID, "--key", KEY, "--timeout", "16"),
            call("thread.history", "--from", ID, "--around", OTHER),
            call("thread.history", "--detail", "false"),
            call("thread.history", "--limit", "101"),
            call("thread.interactions", ID, "--cursor", "1:0"),
            call("thread.interactions", "--cursor", "-1:1"),
            call("thread.interactions", "--cursor", "1:1", "--cursor", "1:2"),
            call(
                "group.move",
                ID,
                "--to",
                "root",
                "--expect-parent",
                OTHER,
                "--before",
                "4",
                "--after",
                "5"),
            call("thread.approve", ID, "--interaction", OTHER),
            call("thread.deny", ID, "--interaction", OTHER, "--key", ID),
            call("thread.decline", ID, "--interaction", OTHER),
            call("thread.answer", ID, "--interaction", OTHER, "--answers", "{\"answers\":[]}"),
            call(
                "thread.answer",
                ID,
                "--interaction",
                OTHER,
                "--key",
                KEY,
                "--answers",
                "{\"a\":1,\"a\":2}"),
            call(
                "thread.answer",
                ID,
                "--interaction",
                OTHER,
                "--key",
                KEY,
                "--answers",
                "{\"answers\":null}"),
            call("schedule.modify", ID, "--expect-version", "0"),
            call("schedule.modify", ID, "--expect-version", "0", "--target", "CONTINUE"));
    for (Envelope envelope : invocations) {
      assertThrows(
          ControlProtocolException.class,
          () -> ControlProtocolValidator.validate(envelope),
          () -> envelope.getExecutionCall().toString());
    }
  }

  @Test
  void preservesEnvironmentReceiptAndResourceUriShapes() {
    String uri = "resource://files/" + KEY;
    for (Envelope envelope :
        List.of(
            call("env.exec", "start", KEY, ID, "C:\\work"),
            call("env.exec", "status", ID),
            call("env.exec", "not-started", KEY),
            call("env.cp", "start", KEY, ID, OTHER, "/from", "/to"),
            call("env.cp", "status", KEY),
            call("env.cp", "publish-local", OTHER),
            call("resource.download", uri))) {
      assertEquals(
          envelope, ControlProtocolCodec.decodeBinary(ControlProtocolCodec.encodeBinary(envelope)));
    }
    for (Envelope envelope :
        List.of(
            call("env.exec", "start", ID, OTHER, "/work"),
            call("env.exec", "start", KEY, ID, "relative"),
            call("env.exec", "status", "0"),
            call("env.exec", "relocate", ID),
            call("env.exec", "publish-local", ID),
            call("env.cp", "start", KEY, ID, ID, "/from", "/to"),
            call("env.cp", "not-started", KEY, "extra"),
            call("env.cp", "publish-local", KEY),
            call("resource.download", "resource://files/" + ID),
            call("resource.download", uri + "/extra"))) {
      assertThrows(
          ControlProtocolException.class,
          () -> ControlProtocolValidator.validate(envelope),
          () -> envelope.getExecutionCall().toString());
    }
  }

  private static Envelope call(String operation, String... args) {
    return ControlProtocolFixtures.executionCallEnvelope().toBuilder()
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
