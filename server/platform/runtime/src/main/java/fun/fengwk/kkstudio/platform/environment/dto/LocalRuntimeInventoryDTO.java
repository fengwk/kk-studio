package fun.fengwk.kkstudio.platform.environment.dto;

import com.fasterxml.jackson.annotation.JsonValue;
import org.jspecify.annotations.Nullable;

import java.util.List;

/** Read-only native inventory projection: safe display labels only, never configs or secrets. */
public record LocalRuntimeInventoryDTO(Status status, boolean partial, List<Item> items) {

  public enum Status {
    OK("ok"),
    UNSUPPORTED("unsupported"),
    UNAVAILABLE("unavailable");

    private final String wire;

    Status(String wire) {
      this.wire = wire;
    }

    @JsonValue
    public String wire() {
      return wire;
    }
  }

  public record Item(String name, @Nullable String description) {}
}
