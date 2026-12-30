package fun.fengwk.kkstudio.studio;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.common.error.DomainException;

import java.util.List;
import java.util.UUID;

class SpaceInputTest {

  @Test
  void acceptsOnlyCanonicalNonnegativeVersions() {
    assertEquals(0L, SpaceInput.version("0"));
    assertEquals(42L, SpaceInput.version("42"));
    assertEquals(Long.MAX_VALUE, SpaceInput.version(Long.toString(Long.MAX_VALUE)));

    // Each malformed, signed, negative, or noncanonical representation must be rejected.
    for (String value : List.of("", " ", "-1", "01", "+1", "9223372036854775808")) {
      assertInvalidArgument(() -> SpaceInput.version(value));
    }
    assertInvalidArgument(() -> SpaceInput.version(null));
  }

  @Test
  void entityIdsRequireCanonicalPositiveDecimalsWithinLongRange() {
    assertEquals(1L, SpaceInput.id("1"));
    assertEquals(Long.MAX_VALUE, SpaceInput.id("9223372036854775807"));

    for (String value : List.of("", "0", "-1", "01", "+1", " 1", "9223372036854775808")) {
      assertInvalidArgument(() -> SpaceInput.id(value));
    }
    assertInvalidArgument(() -> SpaceInput.id(null));
  }

  @Test
  void boundIdsMustBePresentAndPositive() {
    SpaceInput.requireId(1L);
    assertInvalidArgument(() -> SpaceInput.requireId(null));
    assertInvalidArgument(() -> SpaceInput.requireId(0L));
    assertInvalidArgument(() -> SpaceInput.requireId(-1L));
  }

  @Test
  void requestKeysAcceptOnlyCanonicalLowercaseUuids() {
    UUID expected = UUID.fromString("e30755ec-6f20-4a31-8a30-20d2c0304c5a");
    assertEquals(expected, SpaceInput.uuid(expected.toString()));

    // UUID.fromString accepts shortened folders, but input must retain canonical form.
    for (String value : List.of("not-a-uuid", "1-1-1-1-1", expected.toString().toUpperCase())) {
      assertInvalidArgument(() -> SpaceInput.uuid(value));
    }
    assertInvalidArgument(() -> SpaceInput.uuid(SpaceTestIds.nextId().toString()));
    assertInvalidArgument(() -> SpaceInput.uuid(null));
  }

  private static void assertInvalidArgument(Runnable action) {
    DomainException exception = assertThrows(DomainException.class, action::run);
    assertEquals("INVALID_ARGUMENT", exception.reason());
  }
}
