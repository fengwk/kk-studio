# Platform Catalog

The Catalog is the Platform configuration for model providers, logical models and agents described by the [system design](../system-design.md). Provider and Agent names are owner-local route identities; Models and Model Groups share one owner-local logical-name namespace. Stable UUIDs connect these resources in storage, while APIs expose names where users configure or select them. The Platform module owns persistence, validation, ownership and HTTP projections.

## Ownership and stored relationships

[`V1__schema.sql`](../../schema/src/main/resources/db/migration/V1__schema.sql) stores `provider`, `model`, `model_group_member`, `agent` and `agent_subagent`. Each Provider, Model and Agent row has an `owner_user_id`; unique constraints scope Provider and Agent names and Model names to that owner. Composite foreign keys ensure that a Model points only to its owner's Provider and an Agent's `default_model_id` points only to its owner's Model. Group members likewise stay within the same owner, and each member is a single `MODEL`, not another group.

A Provider stores its protocol type, endpoint, credential and configuration. Public Provider DTOs never reveal credential contents: `credential` is only a configured-state projection. A `MODEL` stores its own logical `name`, a Provider reference and `model_id`, the upstream wire identifier. These are distinct values. A `GROUP` stores ordered model references, member variants and group fallback/cooldown configuration; it has no Provider or upstream model ID. The group's public `config` is a derived read-only capability summary.

An Agent stores its driver and driver-specific settings. Builtin Agents use a role prompt, a default Model or Group, optional variant, tools, and skills. Subagent references are owner-scoped rows in `agent_subagent`. Local Agents use `runtime` and optional `model`, `effort`, `nativeAgent`, and literal `launchArgs`; only Claude accepts `nativeAgent`, and pi does not accept launch arguments. Archived Agents remain visible to their owner but are unavailable for selection. The shared Agent projection consists only of `id`, `name`, `description`, `driver`, and `runtime`. See the [Catalog schema](../../schema/src/main/resources/db/migration/V1__schema.sql) and the Platform module's [Catalog behavior](platform.md#catalog) for constraints and mutation rules.

## Accepted turn snapshots

The Catalog adapter for `AgentSnapshotResolver` captures an active Agent by UUID after the caller authorizes its use. The snapshot carries owner, version, driver settings, and ordered model/variant facts. A Builtin request uses the frozen Provider UUID and protocol; the gateway reads credentials separately by that UUID and the frozen owner, not by Actor or display name.

Only the Agent owner can override execution when submitting a new turn. A Builtin override selects an owner-local `modelName` (Model or Group) and an optional `variant` for a Model. A Local override specifies `model`, `effort`, or both; omitted fields retain their configured values. Overrides affect only the frozen turn snapshot, not the stored Agent. Native session reuse compares the effective Local execution settings, including model and effort.

`AgentService` requires `ProductAccessRevocation`, supplied by ChatSpace in the web application. Agent archive and Subagent edge removal run through that boundary in the mutation transaction, before taking Agent row locks.

## HTTP and projections

The REST controllers pass the current `StudioPrincipal.userId()` to owner-scoped services. The API resource is not a global catalog: listing or mutating one user's entries does not select another owner's records.

| Resource | HTTP surface | Projection and behavior |
| --- | --- | --- |
| Agent | [`AgentController`](../../platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/catalog/http/AgentController.java), `/api/platform/agents` | Lists full `AgentDTO` records and supports create, replace, delete and archive. The DTO carries stable IDs and `defaultModelId`; it does not expose the database owner column. |
| Provider | [`ProviderController`](../../platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/catalog/http/ProviderController.java), `/api/platform/providers` | Lists and creates Providers, updates by name, lists remote model IDs, and deletes with `expectedVersion`. `ProviderDTO` exposes credential configured-state only. Provider name and protocol type are fixed at creation. |
| Model / Group | [`ModelController`](../../platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/catalog/http/ModelController.java), `/api/platform/models` | Uses one typed resource contract (`MODEL` or `GROUP`) over the shared logical-name namespace. MODEL includes Provider name and upstream `modelId`; GROUP includes its ordered members. |
| ChatSpace selectors | [`CatalogSummaryController`](../../platform/runtime/src/main/java/fun/fengwk/kkstudio/platform/catalog/http/CatalogSummaryController.java), `/api/platform/agent-summaries` and `/api/platform/model-summaries` | Returns narrow selection projections rather than full editable records. Agent summaries include `name`, `description`, `driver`, `modelName` and `variant`; archived Agents are omitted. `modelName` is the selected model's logical name, resolved from the current owner's model list by `defaultModelId`, not an upstream wire ID. Model summaries include logical `name`, `type`, `defaultVariant` and variant IDs. |

The summary field names preserve the current ChatSpace selector contract. The service calls are owner-scoped for both summary endpoints. Model names are resolved in the same owner scope so an Agent's UUID reference is presented to the frontend as the logical name it can use for selection.

Provider discovery returns candidate upstream model IDs without adding Models to the Catalog. Provider discovery and model HTTP calls use the shared outbound destination policy: all actual DNS answers are checked and the connection is pinned to an authorized IP from that same lookup. Requests do not automatically follow redirects; a redirect target is policy-checked but never contacted, and credentials are not forwarded. Private, loopback, and special addresses are blocked by default. Administrators can set `backendNetwork.allowedPrivateDestinations` to a comma-separated list of exact hostnames or CIDRs. This is separate from `noProxyHosts`, which only selects a route and does not authorize a destination.
