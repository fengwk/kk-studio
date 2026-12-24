package fun.fengwk.kkstudio.platform.harness.local;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.model.provider.ProviderStreamEvent;

import java.util.ArrayList;
import java.util.List;

class LocalTurnEventWriterTest {

  @Test
  void mergesOnlyAdjacentDeltasOfTheSameKind() {
    var text = new ArrayList<ProviderStreamEvent>();
    LocalTurnEventWriter.appendDelta(text, new ProviderStreamEvent.TextDelta("a"), false);
    LocalTurnEventWriter.appendDelta(text, new ProviderStreamEvent.TextDelta("b"), true);
    LocalTurnEventWriter.appendDelta(text, new ProviderStreamEvent.TextDelta("c"), false);
    assertEquals(
        List.of(new ProviderStreamEvent.TextDelta("ab"), new ProviderStreamEvent.TextDelta("c")),
        text);

    var thinking = new ArrayList<ProviderStreamEvent>();
    LocalTurnEventWriter.appendDelta(thinking, new ProviderStreamEvent.ThinkingDelta("x"), true);
    LocalTurnEventWriter.appendDelta(thinking, new ProviderStreamEvent.ThinkingDelta("y"), true);
    assertEquals(List.of(new ProviderStreamEvent.ThinkingDelta("xy")), thinking);

    var mixed = new ArrayList<ProviderStreamEvent>();
    LocalTurnEventWriter.appendDelta(mixed, new ProviderStreamEvent.TextDelta("a"), true);
    LocalTurnEventWriter.appendDelta(mixed, new ProviderStreamEvent.ThinkingDelta("b"), true);
    assertEquals(
        List.of(new ProviderStreamEvent.TextDelta("a"), new ProviderStreamEvent.ThinkingDelta("b")),
        mixed);
  }
}
