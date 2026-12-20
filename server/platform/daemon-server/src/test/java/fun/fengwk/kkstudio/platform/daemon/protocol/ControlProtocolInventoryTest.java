package fun.fengwk.kkstudio.platform.daemon.protocol;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

/** Local inventory query/result validation rejects malformed turnless shapes and labels. */
class ControlProtocolInventoryTest {

  private static Envelope control(LocalTurnControl control) {
    return Envelope.newBuilder()
        .setMessageType(MessageType.LOCAL_TURN_CONTROL)
        .setEnvironmentId(ControlProtocolFixtures.ENVIRONMENT_ID)
        .setLocalTurnControl(control)
        .build();
  }

  private static Envelope result(LocalTurnResult result) {
    return Envelope.newBuilder()
        .setMessageType(MessageType.LOCAL_TURN_RESULT)
        .setEnvironmentId(ControlProtocolFixtures.ENVIRONMENT_ID)
        .setLocalTurnResult(result)
        .build();
  }

  @Test
  void acceptsTurnlessInventoryQueryAndSafeLabelResult() {
    LocalTurnControl query =
        LocalTurnControl.newBuilder()
            .setRequestId("inventory-request")
            .setInventory(
                LocalInventoryQuery.newBuilder()
                    .setRuntime("claude")
                    .setCwd("/workspace/project")
                    .setKind("skills"))
            .build();
    assertDoesNotThrow(() -> ControlProtocolCodec.encodeBinary(control(query)));

    LocalTurnResult reply =
        LocalTurnResult.newBuilder()
            .setRequestId("inventory-request")
            .setInventory(
                LocalInventoryResult.newBuilder()
                    .setKind(LocalInventoryResult.Kind.OK)
                    .setPartial(true)
                    .addItems(
                        LocalInventoryItem.newBuilder()
                            .setName("review")
                            .setDescription("Review code")))
            .build();
    assertDoesNotThrow(() -> ControlProtocolCodec.encodeBinary(result(reply)));
  }

  @Test
  void rejectsMalformedInventoryQueries() {
    LocalTurnControl valid =
        LocalTurnControl.newBuilder()
            .setRequestId("inventory-request")
            .setInventory(
                LocalInventoryQuery.newBuilder()
                    .setRuntime("claude")
                    .setCwd("/workspace/project")
                    .setKind("tools"))
            .build();
    assertThrows(
        ControlProtocolException.class,
        () ->
            ControlProtocolCodec.encodeBinary(
                control(valid.toBuilder().setTurnId("turn-a").build())));
    for (String cwd : new String[] {"relative", " /workspace", "/workspace\n"}) {
      LocalTurnControl invalid =
          valid.toBuilder()
              .setInventory(
                  LocalInventoryQuery.newBuilder()
                      .setRuntime("claude")
                      .setCwd(cwd)
                      .setKind("tools"))
              .build();
      assertThrows(
          ControlProtocolException.class,
          () -> ControlProtocolCodec.encodeBinary(control(invalid)));
    }
    for (String kind : new String[] {"configs", "secrets", ""}) {
      LocalTurnControl invalid =
          valid.toBuilder()
              .setInventory(
                  LocalInventoryQuery.newBuilder()
                      .setRuntime("claude")
                      .setCwd("/workspace/project")
                      .setKind(kind))
              .build();
      assertThrows(
          ControlProtocolException.class,
          () -> ControlProtocolCodec.encodeBinary(control(invalid)));
    }
  }

  @Test
  void rejectsMalformedInventoryResults() {
    LocalTurnResult valid =
        LocalTurnResult.newBuilder()
            .setRequestId("inventory-request")
            .setInventory(
                LocalInventoryResult.newBuilder()
                    .setKind(LocalInventoryResult.Kind.OK)
                    .addItems(LocalInventoryItem.newBuilder().setName("review")))
            .build();
    assertThrows(
        ControlProtocolException.class,
        () ->
            ControlProtocolCodec.encodeBinary(
                result(valid.toBuilder().setTurnId("turn-a").build())));
    assertThrows(
        ControlProtocolException.class,
        () ->
            ControlProtocolCodec.encodeBinary(
                result(
                    valid.toBuilder()
                        .setInventory(LocalInventoryResult.getDefaultInstance())
                        .build())));
    assertThrows(
        ControlProtocolException.class,
        () ->
            ControlProtocolCodec.encodeBinary(
                result(
                    valid.toBuilder()
                        .setInventory(
                            LocalInventoryResult.newBuilder()
                                .setKind(LocalInventoryResult.Kind.UNSUPPORTED)
                                .addItems(LocalInventoryItem.newBuilder().setName("leak")))
                        .build())));
    assertThrows(
        ControlProtocolException.class,
        () ->
            ControlProtocolCodec.encodeBinary(
                result(
                    valid.toBuilder()
                        .setInventory(
                            LocalInventoryResult.newBuilder()
                                .setKind(LocalInventoryResult.Kind.OK)
                                .addItems(LocalInventoryItem.newBuilder().setName("bad\u0000")))
                        .build())));
    assertThrows(
        ControlProtocolException.class,
        () ->
            ControlProtocolCodec.encodeBinary(
                result(
                    valid.toBuilder()
                        .setInventory(
                            LocalInventoryResult.newBuilder()
                                .setKind(LocalInventoryResult.Kind.OK)
                                .addItems(
                                    LocalInventoryItem.newBuilder()
                                        .setName("ok")
                                        .setDescription(
                                            "x"
                                                .repeat(
                                                    ControlProtocolValidator
                                                            .MAX_LOCAL_INVENTORY_DESCRIPTION_CHARS
                                                        + 1))))
                        .build())));
  }
}
