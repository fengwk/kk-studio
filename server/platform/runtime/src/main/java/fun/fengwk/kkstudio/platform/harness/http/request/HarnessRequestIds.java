package fun.fengwk.kkstudio.platform.harness.http.request;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.number.DecimalLongs;

/** Strict decoding of business IDs at the Harness HTTP boundary. */
public final class HarnessRequestIds {

  private HarnessRequestIds() {}

  public static Long parseId(String value, String field) {
    try {
      return DecimalLongs.parsePositive(value, field);
    } catch (IllegalArgumentException error) {
      throw DomainException.validation("request", error.getMessage(), error);
    }
  }
}
