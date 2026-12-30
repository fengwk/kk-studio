package fun.fengwk.kkstudio.platform.catalog.provider;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;

import fun.fengwk.kkstudio.harness.api.retry.ModelHttpErrorPolicy;
import fun.fengwk.kkstudio.harness.model.provider.ProviderType;
import fun.fengwk.kkstudio.platform.account.TestIds;
import fun.fengwk.kkstudio.platform.persistence.test.PostgresSpringTestSupport;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/** Owner-scoped provider persistence and compare-and-set repository contract. */
public class ProviderRepositoryTest extends PostgresSpringTestSupport {

  private static final Long OWNER = TestIds.next();

  @Autowired private ProviderRepository agentProviderRepository;
  @Autowired private JdbcTemplate jdbc;

  @BeforeEach
  void insertOwnerFixture() {
    jdbc.update(
        "insert into studio_user (id, username, password_hash, role) values (?, ?, ?, 'USER')",
        OWNER,
        "provider-test-" + OWNER.toString().substring(0, 8),
        "unused");
  }

  @Test
  public void shouldPersistQueryUpdateAndDeleteProvider() {
    String name = "repository-provider-" + System.nanoTime();
    Provider provider = provider(name);
    assertTrue(agentProviderRepository.create(provider));

    Provider stored = agentProviderRepository.getByName(OWNER, name);
    assertNotNull(stored);
    assertEquals(name, stored.name());
    assertEquals(ProviderType.OPENAI, stored.providerType());
    // Repository 必须显式写入稳定 wire 值，不做隐式 enum 名称转换。
    assertEquals(
        "openai",
        jdbc.queryForObject("select kind from provider where name = ?", String.class, name));
    assertNull(stored.modelCallTimeoutMillis());
    assertNull(stored.modelCallIdleTimeoutMillis());
    assertNull(stored.httpRetryPolicy());
    assertNotNull(stored.createdAt());
    assertNotNull(stored.updatedAt());
    assertTrue(
        agentProviderRepository.listAll(OWNER).stream()
            .anyMatch(candidate -> candidate.name().equals(name)));

    Provider edited = withDescription(stored, "updated");
    assertTrue(agentProviderRepository.updateById(edited, 0L));
    Provider updated = agentProviderRepository.getByName(OWNER, name);
    assertEquals("updated", updated.description());
    assertEquals(Long.valueOf(1L), updated.version());

    assertFalse(agentProviderRepository.updateById(edited, 0L));
    assertTrue(agentProviderRepository.updateById(edited, 1L));
    Provider reread = agentProviderRepository.getByName(OWNER, name);
    assertEquals(Long.valueOf(2L), reread.version());

    assertFalse(agentProviderRepository.deleteById(OWNER, provider.id(), 0L));
    assertTrue(agentProviderRepository.deleteById(OWNER, provider.id(), 2L));
    assertNull(agentProviderRepository.getByName(OWNER, name));
    assertFalse(agentProviderRepository.deleteById(OWNER, provider.id(), 3L));
  }

  @Test
  public void shouldIsolateSameNameProvidersByOwner() {
    Long otherOwner = TestIds.next();
    jdbc.update(
        "insert into studio_user (id, username, password_hash, role) values (?, ?, ?, 'ADMIN')",
        otherOwner,
        "provider-owner-" + otherOwner.toString().substring(0, 8),
        "unused");
    String name = "owner-scoped-provider-" + System.nanoTime();
    Provider first = provider(name);
    Provider second =
        new Provider(
            TestIds.next(),
            otherOwner,
            name,
            null,
            ProviderType.OPENAI,
            null,
            null,
            null,
            null,
            null,
            null,
            null,
            null);

    assertTrue(agentProviderRepository.create(first));
    assertTrue(agentProviderRepository.create(second));
    assertNotEquals(first.id(), second.id());
    assertEquals(first.id(), agentProviderRepository.getByName(OWNER, name).id());
    assertEquals(second.id(), agentProviderRepository.getByName(otherOwner, name).id());
    // Admin is not a catalog owner bypass, even when the Long is known.
    assertNull(agentProviderRepository.getById(otherOwner, first.id()));
    assertFalse(agentProviderRepository.deleteById(otherOwner, first.id(), 0L));
    assertFalse(
        agentProviderRepository.updateById(first.toBuilder().ownerUserId(otherOwner).build(), 0L));
    assertEquals(
        1,
        agentProviderRepository.listAll(OWNER).stream().filter(p -> p.name().equals(name)).count());
  }

  @Test
  public void shouldAllowExactlyOneConcurrentCompareAndSetUpdate() throws Exception {
    String name = "concurrent-provider-" + System.nanoTime();
    assertTrue(agentProviderRepository.create(provider(name)));

    Provider current = agentProviderRepository.getByName(OWNER, name);
    Provider first = withDescription(current, "first");
    Provider second = withDescription(current, "second");

    CountDownLatch ready = new CountDownLatch(2);
    CountDownLatch start = new CountDownLatch(1);
    ExecutorService executor = Executors.newFixedThreadPool(2);
    try {
      Future<Boolean> firstResult =
          executor.submit(
              () -> {
                ready.countDown();
                start.await();
                return agentProviderRepository.updateById(first, 0L);
              });
      Future<Boolean> secondResult =
          executor.submit(
              () -> {
                ready.countDown();
                start.await();
                return agentProviderRepository.updateById(second, 0L);
              });
      assertTrue(ready.await(5, TimeUnit.SECONDS));
      start.countDown();

      int successfulUpdates = (firstResult.get() ? 1 : 0) + (secondResult.get() ? 1 : 0);
      assertEquals(1, successfulUpdates);
      Provider reread = agentProviderRepository.getByName(OWNER, name);
      assertEquals(Long.valueOf(1L), reread.version());
      assertTrue("first".equals(reread.description()) || "second".equals(reread.description()));
    } finally {
      executor.shutdownNow();
    }
  }

  @Test
  public void shouldRoundTripNullableTimeoutsAndRetryOverrideShape() {
    String name = "roundtrip-provider-" + System.nanoTime();
    Provider initial = provider(name);
    assertTrue(agentProviderRepository.create(initial));

    Provider storedInitial = agentProviderRepository.getByName(OWNER, name);
    assertNull(storedInitial.modelCallTimeoutMillis());
    assertNull(storedInitial.modelCallIdleTimeoutMillis());
    assertNull(storedInitial.httpRetryPolicy());
    assertEquals(
        1,
        jdbc.queryForObject(
            "select count(*) from provider where id = ? and model_call_timeout_millis is null"
                + " and model_call_idle_timeout_millis is null and http_retry_status_codes is null",
            Integer.class,
            initial.id()));

    Provider disabled =
        storedInitial.toBuilder().httpRetryPolicy(new ModelHttpErrorPolicy(List.of())).build();
    assertTrue(agentProviderRepository.updateById(disabled, 0L));
    Provider storedDisabled = agentProviderRepository.getByName(OWNER, name);
    assertNotNull(storedDisabled.httpRetryPolicy());
    assertEquals(List.of(), storedDisabled.httpRetryStatusCodes());
    assertEquals(
        1,
        jdbc.queryForObject(
            "select count(*) from provider where id = ? and http_retry_status_codes is not null"
                + " and cardinality(http_retry_status_codes) = 0",
            Integer.class,
            initial.id()));

    Provider valued =
        storedDisabled.toBuilder()
            .modelCallTimeoutMillis(120_000L)
            .modelCallIdleTimeoutMillis(3_000L)
            .httpRetryPolicy(new ModelHttpErrorPolicy(List.of(408, 429)))
            .build();
    assertTrue(agentProviderRepository.updateById(valued, 1L));
    Provider storedValued = agentProviderRepository.getByName(OWNER, name);
    assertEquals(Long.valueOf(120_000L), storedValued.modelCallTimeoutMillis());
    assertEquals(Long.valueOf(3_000L), storedValued.modelCallIdleTimeoutMillis());
    assertEquals(List.of(408, 429), storedValued.httpRetryStatusCodes());
  }

  @Test
  public void shouldRejectInvalidProviderColumnValuesAtDatabaseChecks() {
    String name = "checked-provider-" + System.nanoTime();
    Provider provider = provider(name);
    assertTrue(agentProviderRepository.create(provider));

    assertThrows(
        DataIntegrityViolationException.class,
        () ->
            jdbc.update(
                "update provider set model_call_timeout_millis = 0 where id = ?", provider.id()));
    assertThrows(
        DataIntegrityViolationException.class,
        () ->
            jdbc.update(
                "update provider set model_call_idle_timeout_millis = -1 where id = ?",
                provider.id()));
    assertThrows(
        DataIntegrityViolationException.class,
        () ->
            jdbc.update(
                "update provider set http_retry_status_codes = array[429, null]::integer[] where id = ?",
                provider.id()));
  }

  private Provider provider(String name) {
    return new Provider(
        TestIds.next(),
        OWNER,
        name,
        null,
        ProviderType.OPENAI,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null);
  }

  private static Provider withDescription(Provider source, String description) {
    return source.toBuilder().description(description).build();
  }
}
