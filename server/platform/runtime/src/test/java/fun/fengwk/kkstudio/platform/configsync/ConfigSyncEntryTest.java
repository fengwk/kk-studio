package fun.fengwk.kkstudio.platform.configsync;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.common.error.DomainException;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

class ConfigSyncEntryTest {

  @Test
  void readsValidFieldsAndTracksConsumedKeys() {
    // Successful reads prove absent optional values differ from present values and known keys are
    // consumed.
    Map<String, Object> raw = new LinkedHashMap<>();
    raw.put("name", "Ada");
    raw.put("large", BigInteger.valueOf(Long.MAX_VALUE));
    raw.put("numbers", List.of(1, Long.valueOf(2), BigInteger.valueOf(3)));
    raw.put("nullable", null);
    raw.put("extra", 7);
    ConfigSyncEntry entry = new ConfigSyncEntry(raw, "providers[0]");

    assertEquals("providers[0]", entry.path());
    assertTrue(entry.contains("nullable"));
    assertFalse(entry.contains("absent"));
    assertEquals("Ada", entry.reqString("name"));
    assertEquals("Ada", entry.reqName("name"));
    assertEquals(Long.MAX_VALUE, entry.optLong("large"));
    assertEquals(List.of(1, 2, 3), entry.optIntegerList("numbers"));
    assertNull(entry.optString("nullable"));
    assertEquals(Set.of("extra"), entry.unknownKeys());
    assertEquals(7, entry.node("extra"));
    assertEquals(Set.of(), entry.unknownKeys());
  }

  @Test
  void missingAndMalformedScalarValuesAreRejectedAtTheirFieldPath() {
    // Required values and every typed optional scalar reject invalid forms without exposing their
    // values.
    ConfigSyncEntry empty = new ConfigSyncEntry(Map.of(), "models[2]");
    assertThrows(DomainException.class, () -> empty.reqString("name"));
    assertThrows(DomainException.class, () -> empty.reqName("name"));
    assertThrows(
        DomainException.class,
        () -> new ConfigSyncEntry(map("name", 3), "models[2]").optString("name"));
    assertThrows(
        DomainException.class,
        () -> new ConfigSyncEntry(map("name", " "), "models[2]").reqName("name"));
    assertThrows(
        DomainException.class,
        () -> new ConfigSyncEntry(map("name", " name "), "models[2]").reqName("name"));
    assertThrows(
        DomainException.class,
        () -> new ConfigSyncEntry(map("count", new BigDecimal("2")), "models[2]").optLong("count"));
    assertThrows(
        DomainException.class,
        () ->
            new ConfigSyncEntry(map("count", new BigInteger("9223372036854775808")), "models[2]")
                .optLong("count"));
    assertThrows(
        DomainException.class,
        () -> new ConfigSyncEntry(map("count", "2"), "models[2]").optLong("count"));
    assertNull(empty.optLong("absent"));
    assertNull(empty.optIntegerList("absent"));
  }

  @Test
  void integerListsRejectWrongContainersElementsAndOverflow() {
    // List-element failures cover non-integral, null, unsupported and out-of-range numbers.
    assertThrows(
        DomainException.class,
        () -> new ConfigSyncEntry(map("codes", 1), "items").optIntegerList("codes"));
    assertThrows(
        DomainException.class,
        () ->
            new ConfigSyncEntry(map("codes", List.of(new BigDecimal("1"))), "items")
                .optIntegerList("codes"));
    assertThrows(
        DomainException.class,
        () -> new ConfigSyncEntry(map("codes", List.of(1.5d)), "items").optIntegerList("codes"));
    assertThrows(
        DomainException.class,
        () -> new ConfigSyncEntry(map("codes", List.of("1")), "items").optIntegerList("codes"));
    assertThrows(
        DomainException.class,
        () ->
            new ConfigSyncEntry(
                    map("codes", List.of(BigInteger.valueOf((long) Integer.MAX_VALUE + 1))),
                    "items")
                .optIntegerList("codes"));
    assertThrows(
        DomainException.class,
        () ->
            new ConfigSyncEntry(map("codes", Arrays.asList((Object) null)), "items")
                .optIntegerList("codes"));
  }

  private static Map<String, Object> map(String key, Object value) {
    Map<String, Object> result = new LinkedHashMap<>();
    result.put(key, value);
    return result;
  }
}
