package fun.fengwk.kkstudio.common.resource;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.UUID;

class ResourceUriTest {

  @Test
  void findsResourceReferencesInModelVisibleText() {
    UUID first = UUID.fromString("0f8fad5b-d9cb-469f-a165-70867728950e");
    assertEquals(
        List.of(first),
        ResourceUri.referencedFiles("See [image](resource://files/" + first + ")."));
  }
}
