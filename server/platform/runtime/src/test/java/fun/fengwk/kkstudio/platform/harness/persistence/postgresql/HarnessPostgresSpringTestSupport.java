package fun.fengwk.kkstudio.platform.harness.persistence.postgresql;

import fun.fengwk.kkstudio.platform.persistence.test.PostgresSpringTestSupport;

/** Harness integration tests share the Platform PostgreSQL context and its deterministic IDs. */
public abstract class HarnessPostgresSpringTestSupport extends PostgresSpringTestSupport {}
