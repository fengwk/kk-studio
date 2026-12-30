package fun.fengwk.kkstudio.harness.runtime.compaction;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class CompactionPromptsTest {

  @Test
  void compactedContextWrapsTheSummaryVerbatim() {
    String summary = "  <note> & \"quoted\"\n第二行 {{value}}  ";
    String context = CompactionPrompts.compactedContext(summary);
    assertTrue(context.contains("<summary>\n" + summary + "\n</summary>"));
    for (String part : new String[] {"<summary>", summary, "</summary>"}) {
      assertEquals(context.indexOf(part), context.lastIndexOf(part));
    }
  }
}
