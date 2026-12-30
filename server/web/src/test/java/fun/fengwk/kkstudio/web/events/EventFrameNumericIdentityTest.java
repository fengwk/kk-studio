package fun.fengwk.kkstudio.web.events;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import fun.fengwk.kkstudio.harness.codec.RealtimeEventJsonCodec;

import java.util.List;

class EventFrameNumericIdentityTest {
  private final EventFrameCodec codec =
      new EventFrameCodec(mock(RealtimeEventJsonCodec.class), JsonMapper.builder().build());

  @Test
  void parsesAdjacentLargeIdsWithoutRounding() {
    var frame =
        assertInstanceOf(
            EventFrameCodec.SubscriptionFrame.class,
            codec.decode(subscribe("\"9007199254740992\"", "\"9007199254740993\"")));
    assertEquals(9007199254740992L, frame.resource().id());
    assertEquals(9007199254740993L, frame.afterEntryId());
  }

  @Test
  void rejectsNoncanonicalIdsAndNumericTokens() {
    for (String bad : List.of("1", "\"0\"", "\"01\"", "\"+1\"", "\"9223372036854775808\"")) {
      assertThrows(IllegalArgumentException.class, () -> codec.decode(subscribe(bad, "\"1\"")));
      assertThrows(IllegalArgumentException.class, () -> codec.decode(subscribe("\"1\"", bad)));
    }
  }

  private static String subscribe(String id, String afterEntryId) {
    return "{\"type\":\"subscribe\",\"resource\":{\"kind\":\"thread\",\"id\":"
        + id
        + "},\"afterEntryId\":"
        + afterEntryId
        + "}";
  }
}
