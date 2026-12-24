package fun.fengwk.kkstudio.harness.model;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

import java.util.UUID;

/** FrozenModelIdentity 只接受 canonical owner:asset UUID 文本。 */
class FrozenModelIdentityTest {

  private static final UUID OWNER = new UUID(0L, 1L);
  private static final UUID ASSET = new UUID(0L, 2L);

  @Test
  void roundTripsCanonicalIdentity() {
    String encoded = new FrozenModelIdentity(OWNER, ASSET).encode();
    assertEquals(
        "00000000-0000-0000-0000-000000000001:00000000-0000-0000-0000-000000000002", encoded);
    assertEquals(new FrozenModelIdentity(OWNER, ASSET), FrozenModelIdentity.decode(encoded));
  }

  @Test
  void rejectsMalformedInput() {
    assertThrows(IllegalArgumentException.class, () -> FrozenModelIdentity.decode(null));
    assertThrows(IllegalArgumentException.class, () -> FrozenModelIdentity.decode(""));
    assertThrows(IllegalArgumentException.class, () -> FrozenModelIdentity.decode("owner"));
    assertThrows(
        IllegalArgumentException.class,
        () -> FrozenModelIdentity.decode(":00000000-0000-0000-0000-000000000002"));
    assertThrows(
        IllegalArgumentException.class,
        () -> FrozenModelIdentity.decode("00000000-0000-0000-0000-000000000001:"));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            FrozenModelIdentity.decode(
                "00000000-0000-0000-0000-000000000001:00000000-0000-0000-0000-000000000002:00000000-0000-0000-0000-000000000003"));
    assertThrows(
        IllegalArgumentException.class,
        () -> FrozenModelIdentity.decode("not-a-uuid:00000000-0000-0000-0000-000000000002"));
    assertThrows(
        IllegalArgumentException.class,
        () -> FrozenModelIdentity.decode("00000000-0000-0000-0000-000000000001:not-a-uuid"));
  }

  @Test
  void rejectsNonCanonicalUuidText() {
    assertThrows(
        IllegalArgumentException.class,
        () ->
            FrozenModelIdentity.decode(
                "00000000-0000-0000-0000-000000000001:00000000-0000-0000-0000-00000000000A"));
    assertThrows(
        IllegalArgumentException.class,
        () -> FrozenModelIdentity.decode("00000000-0000-0000-0000-000000000001:{}"));
  }
}
