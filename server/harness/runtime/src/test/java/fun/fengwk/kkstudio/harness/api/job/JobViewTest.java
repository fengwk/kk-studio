package fun.fengwk.kkstudio.harness.api.job;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

import java.time.Instant;

class JobViewTest {
  private static final String EMOJI = "\uD83D\uDE00";

  private static JobView view(String title, String activity) {
    return new JobView(
        "job",
        JobKind.SHELL,
        JobStatus.RUNNING,
        title,
        null,
        null,
        activity,
        null,
        null,
        null,
        null,
        Instant.EPOCH,
        null,
        null,
        true,
        JobSource.NATIVE);
  }

  @Test
  void limitsTitleAndActivityByCodePoints() {
    String boundary = EMOJI.repeat(200);
    var view = assertDoesNotThrow(() -> view(boundary, boundary));
    assertEquals(boundary, view.title());
    assertEquals(boundary, view.activity());
    assertThrows(IllegalArgumentException.class, () -> view(boundary + "a", null));
    assertThrows(IllegalArgumentException.class, () -> view("title", boundary + "a"));
  }
}
