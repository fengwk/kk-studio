package fun.fengwk.kkstudio.chatspace;

import fun.fengwk.kkstudio.common.error.DomainException;

import java.util.UUID;

public final class ChatSpaceInput {
  private ChatSpaceInput() {}

  public static long version(String value) {
    try {
      long parsed = Long.parseLong(value);
      if (parsed >= 0 && Long.toString(parsed).equals(value)) {
        return parsed;
      }
    } catch (NumberFormatException ex) {
      throw invalid("Expected a nonnegative version");
    }
    throw invalid("Expected a nonnegative version");
  }

  public static UUID uuid(String value) {
    if (value == null) {
      throw invalid("Expected a canonical UUID");
    }
    try {
      UUID parsed = UUID.fromString(value);
      if (parsed.toString().equals(value)) {
        return parsed;
      }
    } catch (IllegalArgumentException ex) {
      throw invalid("Expected a canonical UUID");
    }
    throw invalid("Expected a canonical UUID");
  }

  private static DomainException invalid(String message) {
    return DomainException.validationReason("INVALID_ARGUMENT", message);
  }
}
