package fun.fengwk.kkstudio.platform.catalog.definition;

import fun.fengwk.kkstudio.platform.catalog.model.Model;

import java.util.UUID;

/** Immutable catalog selection boundary for a particular owner and configuration version. */
public record AgentSnapshot(
    Agent agent,
    UUID ownerUserId,
    long version,
    UUID environmentId,
    Model model,
    String effectiveVariant) {}
