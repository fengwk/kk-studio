package fun.fengwk.kkstudio.harness.model;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class ModelInputModalityTest {

  // MIME 前缀决定媒体模态，只有 application/pdf 映射为 DOCUMENT，其余类型走文本回退。
  @ParameterizedTest
  @CsvSource({
    "image/png, IMAGE",
    "audio/mpeg, AUDIO",
    "video/mp4, VIDEO",
    "application/pdf, DOCUMENT",
    "text/plain,",
    "application/json,"
  })
  void mapsSupportedMediaTypesAndRejectsOthers(String mediaType, ModelInputModality expected) {
    assertEquals(expected, ModelInputModality.fromMediaType(mediaType));
  }

  @Test
  void returnsNullForMissingMediaType() {
    assertNull(ModelInputModality.fromMediaType(null));
  }
}
