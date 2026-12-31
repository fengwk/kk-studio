package fun.fengwk.kkstudio.platform.daemon.protocol;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.google.protobuf.ByteString;
import org.junit.jupiter.api.Test;

/** IDE 恢复请求与回执的协议边界。 */
class ControlProtocolIdeRecoveryTest {

  private static final String KEY = "a".repeat(64);
  private static final String VERSION = "12345678-1234-4234-8234-123456789abc";

  @Test
  void requiresActorAndRecoveryPayloadButNoViewBinding() {
    var list = recovery(IdeRecoveryRequest.getDefaultInstance());
    assertDoesNotThrow(() -> ControlProtocolIdeChecks.validateIdeCommand(list));
    rejectCommand(list.toBuilder().clearActorId());
    rejectCommand(list.toBuilder().setActorId(0));
    rejectCommand(list.toBuilder().clearRecovery());
    rejectCommand(list.toBuilder().setBindingEpoch(1));
    rejectCommand(list.toBuilder().setDiscard(false));
    rejectCommand(list.toBuilder().clearActorId().setAction(IdeAction.LIST_VIEWS));
  }

  @Test
  void boundsRecoverySelectorsByUtf8BytesAndRejectsNegativePositions() {
    var page = IdeRecoveryRequest.newBuilder().setCursor(KEY).build();
    var read =
        IdeRecoveryRequest.newBuilder()
            .setKey(KEY)
            .setVersion(VERSION)
            .setDocument(1)
            .setOffset(256 * 1024)
            .build();
    assertDoesNotThrow(() -> ControlProtocolIdeChecks.validateIdeCommand(recovery(page)));
    assertDoesNotThrow(() -> ControlProtocolIdeChecks.validateIdeCommand(recovery(read)));

    String oversized = "a".repeat(62) + "界";
    rejectRequest(page.toBuilder().setCursor(oversized));
    rejectRequest(read.toBuilder().setKey(oversized));
    rejectRequest(read.toBuilder().setVersion(VERSION + "0"));
    rejectRequest(read.toBuilder().setDocument(-1));
    rejectRequest(read.toBuilder().setOffset(-1));
  }

  @Test
  void limitsRecoveryPagesTo64Entries() {
    var page = IdeRecoveryResponse.newBuilder();
    for (int i = 0; i < 64; i++) {
      page.addEntries(
          IdeRecoveryEntry.newBuilder().setKey("%064x".formatted(i)).setVersion(VERSION));
    }
    var full = IdeResult.newBuilder().setOk(true).setRecovery(page).build();
    assertDoesNotThrow(() -> ControlProtocolIdeChecks.validateIdeResult(full));
    page.addEntries(IdeRecoveryEntry.newBuilder().setKey(KEY).setVersion(VERSION));
    rejectResult(full.toBuilder().setRecovery(page));
  }

  @Test
  void limitsRecoveryContentTo256KiB() {
    int limit = 256 * 1024;
    var chunk = IdeRecoveryResponse.newBuilder().setPath("draft.txt").setMore(true);
    chunk.setContent(ByteString.copyFrom(new byte[limit]));
    var full = IdeResult.newBuilder().setOk(true).setRecovery(chunk).build();
    assertDoesNotThrow(() -> ControlProtocolIdeChecks.validateIdeResult(full));
    chunk.setContent(ByteString.copyFrom(new byte[limit + 1]));
    rejectResult(full.toBuilder().setRecovery(chunk));
  }

  @Test
  void recoveryAcknowledgementCannotCarryErrorsOrViewState() {
    var ack =
        IdeResult.newBuilder()
            .setOk(true)
            .setRecovery(IdeRecoveryResponse.getDefaultInstance())
            .build();
    assertDoesNotThrow(() -> ControlProtocolIdeChecks.validateIdeResult(ack));
    rejectResult(ack.toBuilder().clearOk());
    rejectResult(ack.toBuilder().setOk(false).setCode("NOT_FOUND").setMessage("Missing draft"));
    rejectResult(ack.toBuilder().setCode("NOT_FOUND"));
    rejectResult(ack.toBuilder().setMessage("Missing draft"));
    rejectResult(ack.toBuilder().setRevision(0));
    rejectResult(ack.toBuilder().addViews(IdeViewSummary.getDefaultInstance()));
    rejectResult(ack.toBuilder().setViewId(VERSION));
  }

  private static IdeCommand recovery(IdeRecoveryRequest request) {
    return IdeCommand.newBuilder()
        .setAction(IdeAction.RECOVERY)
        .setActorId(1)
        .setRecovery(request)
        .build();
  }

  private static void rejectRequest(IdeRecoveryRequest.Builder request) {
    rejectCommand(recovery(request.build()).toBuilder());
  }

  private static void rejectCommand(IdeCommand.Builder command) {
    assertThrows(
        ControlProtocolException.class,
        () -> ControlProtocolIdeChecks.validateIdeCommand(command.build()));
  }

  private static void rejectResult(IdeResult.Builder result) {
    assertThrows(
        ControlProtocolException.class,
        () -> ControlProtocolIdeChecks.validateIdeResult(result.build()));
  }
}
