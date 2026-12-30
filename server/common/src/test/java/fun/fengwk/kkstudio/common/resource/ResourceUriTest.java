package fun.fengwk.kkstudio.common.resource;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.UUID;

class ResourceUriTest {

  private static final UUID FILE_TOKEN = UUID.fromString("0f8fad5b-d9cb-469f-a165-70867728950e");
  private static final String URI = ResourceRef.sessionResourceUri(FILE_TOKEN);

  @Test
  void findsResourceReferencesInModelVisibleText() {
    assertEquals(
        List.of(FILE_TOKEN),
        ResourceUri.referencedFiles("Saved to " + URI + ". See [image](" + URI + ")."));
  }

  @ParameterizedTest
  @ValueSource(strings = {".", ", next", "! Next", "。继续", "！", "…", ")."})
  void acceptsTrailingProsePunctuation(String suffix) {
    assertEquals(List.of(FILE_TOKEN), ResourceUri.referencedFiles("Saved to " + URI + suffix));
  }

  @ParameterizedTest
  @ValueSource(
      strings = {".png", "/extra", "?q=1", "?", "#frag", "%2Fextra", ";param", "a", "\\extra"})
  void doesNotRecognizePrefixesOfInvalidUris(String suffix) {
    assertEquals(List.of(), ResourceUri.referencedFiles("See [image](" + URI + suffix + ")."));
  }

  @Test
  void doesNotRecognizeAnEmbeddedUrlOrNoncanonicalToken() {
    assertEquals(
        List.of(),
        ResourceUri.referencedFiles(
            "https://example.com/"
                + URI
                + " resource://files/0F8fad5b-d9cb-469f-a165-70867728950e"));
  }
}
