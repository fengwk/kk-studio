package fun.fengwk.kkstudio.platform.catalog.dto;

import java.util.Objects;

/**
 * Tool catalog provider identity and display name.
 *
 * @param kind provider kind
 * @param id contributor identity
 * @param name display name
 */
public record ToolProviderDTO(ToolProviderKind kind, String id, String name) {

  public ToolProviderDTO {
    Objects.requireNonNull(kind, "kind");
    Objects.requireNonNull(id, "id");
    Objects.requireNonNull(name, "name");
  }
}
