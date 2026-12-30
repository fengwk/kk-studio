package fun.fengwk.kkstudio.chatspace;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.common.error.DomainException;

import java.util.List;
import java.util.UUID;

class ChatSpaceInputTest {

  @Test
  void acceptsOnlyCanonicalNonnegativeVersions() {
    assertEquals(0L, ChatSpaceInput.version("0"));
    assertEquals(42L, ChatSpaceInput.version("42"));
    assertEquals(Long.MAX_VALUE, ChatSpaceInput.version(Long.toString(Long.MAX_VALUE)));

    // Each malformed, signed, negative, or noncanonical representation must be rejected.
    for (String value : List.of("", " ", "-1", "01", "+1", "9223372036854775808")) {
      assertInvalidArgument(() -> ChatSpaceInput.version(value));
    }
    assertInvalidArgument(() -> ChatSpaceInput.version(null));
  }

  @Test
  void entityIdsRequireCanonicalPositiveDecimalsWithinLongRange() {
    assertEquals(1L, ChatSpaceInput.id("1"));
    assertEquals(Long.MAX_VALUE, ChatSpaceInput.id("9223372036854775807"));

    for (String value : List.of("", "0", "-1", "01", "+1", " 1", "9223372036854775808")) {
      assertInvalidArgument(() -> ChatSpaceInput.id(value));
    }
    assertInvalidArgument(() -> ChatSpaceInput.id(null));
  }

  @Test
  void boundIdsMustBePresentAndPositive() {
    ChatSpaceInput.requireId(1L);
    assertInvalidArgument(() -> ChatSpaceInput.requireId(null));
    assertInvalidArgument(() -> ChatSpaceInput.requireId(0L));
    assertInvalidArgument(() -> ChatSpaceInput.requireId(-1L));
  }

  @Test
  void requestKeysAcceptOnlyCanonicalLowercaseUuids() {
    UUID expected = UUID.fromString("e30755ec-6f20-4a31-8a30-20d2c0304c5a");
    assertEquals(expected, ChatSpaceInput.uuid(expected.toString()));

    // UUID.fromString accepts shortened groups, but input must retain canonical form.
    for (String value : List.of("not-a-uuid", "1-1-1-1-1", expected.toString().toUpperCase())) {
      assertInvalidArgument(() -> ChatSpaceInput.uuid(value));
    }
    assertInvalidArgument(() -> ChatSpaceInput.uuid(ChatSpaceTestIds.nextId().toString()));
    assertInvalidArgument(() -> ChatSpaceInput.uuid(null));
  }

  private static void assertInvalidArgument(Runnable action) {
    DomainException exception = assertThrows(DomainException.class, action::run);
    assertEquals("INVALID_ARGUMENT", exception.reason());
  }
}
