package fun.fengwk.kkstudio.platform.account;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.util.HexFormat;
import java.util.UUID;

class StudioSessionDigestTest {

  private static final String VALUE = "a".repeat(64);

  private final ObjectMapper mapper = new ObjectMapper();

  @Test
  void serializesAsBareHexStringAndDeserializesFromThatString() throws Exception {
    StudioSessionDigest digest = new StudioSessionDigest(VALUE);

    assertEquals("\"" + VALUE + "\"", mapper.writeValueAsString(digest));
    assertEquals(digest, mapper.readValue("\"" + VALUE + "\"", StudioSessionDigest.class));
  }

  @Test
  void derivesStableLoginSessionIdFromDigestBytes() {
    StudioSessionDigest digest = new StudioSessionDigest(VALUE);

    assertEquals(UUID.nameUUIDFromBytes(HexFormat.of().parseHex(VALUE)), digest.loginSessionId());
    assertEquals(
        StudioAccountService.loginSessionId("token"),
        StudioAccountService.sessionDigest("token").loginSessionId());
  }

  @Test
  void validatesCanonicalDigestAndRedactsItsValue() {
    assertThrows(IllegalArgumentException.class, () -> new StudioSessionDigest("raw-token"));
    assertThrows(IllegalArgumentException.class, () -> new StudioSessionDigest("A".repeat(64)));
    assertThrows(NullPointerException.class, () -> new StudioSessionDigest(null));

    StudioSessionDigest digest = new StudioSessionDigest(VALUE);
    assertTrue(digest.toString().contains("redacted"));
    assertFalse(digest.toString().contains(VALUE));
  }
}
