package fun.fengwk.kkstudio.harness.api.job;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

class JobTitlesTest {
  private static final String EMOJI = "\uD83D\uDE00";

  @Test
  void limitsTitlesByCodePoints() {
    String boundary = EMOJI.repeat(200);
    assertEquals(boundary, JobTitles.normalize(boundary));
    assertThrows(IllegalArgumentException.class, () -> JobTitles.normalize(boundary + EMOJI));
  }
}
