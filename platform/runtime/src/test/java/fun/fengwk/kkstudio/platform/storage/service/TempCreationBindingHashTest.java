package fun.fengwk.kkstudio.platform.storage.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

import org.junit.jupiter.api.Test;

import java.util.UUID;

class TempCreationBindingHashTest {
  private static final UUID ACTOR = UUID.fromString("00000000-0000-0000-0000-000000000001");
  private static final UUID SPACE = UUID.fromString("00000000-0000-0000-0000-000000000002");
  private static final UUID KEY = UUID.fromString("00000000-0000-0000-0000-000000000003");

  @Test
  void hashesNetworkOrderActorAndSpaceBytesBeforeCanonicalKeyText() {
    assertEquals(
        "38a0b199f98a1fb6ee0bc08a98e6997cbf6db27c9d6fd499740f0b170def9111",
        TempCreationBindingHash.sha256(ACTOR, SPACE, KEY));
    assertNotEquals(
        TempCreationBindingHash.sha256(ACTOR, SPACE, KEY),
        TempCreationBindingHash.sha256(SPACE, ACTOR, KEY));
  }
}
