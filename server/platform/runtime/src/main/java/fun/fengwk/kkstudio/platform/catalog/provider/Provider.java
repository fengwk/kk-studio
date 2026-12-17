package fun.fengwk.kkstudio.platform.catalog.provider;

import lombok.Builder;

import fun.fengwk.kkstudio.harness.model.provider.ProviderType;

import java.time.Instant;
import java.util.UUID;

/** User-owned Provider row. Credentials are sensitive and never included in public DTOs. */
@Builder(toBuilder = true)
public record Provider(
    UUID id,
    UUID ownerUserId,
    String name,
    String description,
    ProviderType providerType,
    String baseUrl,
    String credential,
    String configJson,
    Long version,
    Instant createdAt,
    Instant updatedAt) {

  /** Do not expose credential or configuration in logs. */
  @Override
  public String toString() {
    return "Provider[id="
        + id
        + ", name="
        + name
        + ", providerType="
        + providerType
        + ", version="
        + version
        + "]";
  }
}
