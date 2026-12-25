package fun.fengwk.kkstudio.canvas;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import org.junit.jupiter.api.Test;

import java.util.List;

/** Canvas Function 内部端口（Run 异常、人工决议与 Blob 事实）的契约。 */
class CanvasFunctionPortsTest {

  /** BlobFacts 冻结媒体事实。 */
  @Test
  void blobFactsFreezeFacts() {
    BlobFacts facts = new BlobFacts("image/png", 1024L, 800L, 600L, null);

    assertEquals("image/png", facts.mediaType());
    assertEquals(1024L, facts.sizeBytes());
    assertEquals(800L, facts.width());
    assertEquals(600L, facts.height());
    assertNull(facts.durationMs());
  }

  /** 人工决议枚举是 UNKNOWN Run 的唯一处置集合。 */
  @Test
  void unknownResolutionEnumeratesAllOutcomes() {
    assertEquals(
        List.of(
            CanvasFunctionUnknownResolution.RESUME,
            CanvasFunctionUnknownResolution.FAILED,
            CanvasFunctionUnknownResolution.CANCELLED),
        List.of(CanvasFunctionUnknownResolution.values()));
  }
}
