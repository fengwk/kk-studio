package fun.fengwk.kkstudio.platform.harness.builtin.store;

import org.springframework.jdbc.core.RowMapper;

import fun.fengwk.kkstudio.common.id.Uuids;
import fun.fengwk.kkstudio.harness.builtin.port.store.ModelGroupCooldowns;
import fun.fengwk.kkstudio.platform.catalog.model.GroupCooldownRepository;
import fun.fengwk.kkstudio.platform.harness.store.PostgresqlHarnessTransaction;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

/** Transaction-bound Catalog view for Builtin model group cooldowns. */
final class PostgresqlModelGroupCooldowns implements ModelGroupCooldowns {

  private static final GroupCooldownRepository REPOSITORY = new GroupCooldownRepository();

  private final GroupCooldownRepository.Sql sql;

  PostgresqlModelGroupCooldowns(PostgresqlHarnessTransaction tx) {
    sql =
        new GroupCooldownRepository.Sql() {
          @Override
          public void checkOpen() {
            tx.checkOpen();
          }

          @Override
          public Instant now() {
            return tx.now();
          }

          @Override
          public <T> Optional<T> queryOne(
              String statement, RowMapper<T> mapper, Object... arguments) {
            return tx.queryOne(statement, mapper, arguments);
          }

          @Override
          public int update(String statement, Object... arguments) {
            return tx.updateJdbc(statement, arguments);
          }
        };
  }

  @Override
  public boolean isCooling(
      String groupRef, long groupVersion, String memberModelRef, String memberVariant) {
    UUID groupId = Uuids.parseCanonical(groupRef, "groupRef");
    UUID memberId = Uuids.parseCanonical(memberModelRef, "memberModelRef");
    UUID ownerUserId = groupOwner(groupId);
    return ownerUserId != null
        && REPOSITORY.isCooling(ownerUserId, sql, groupId, groupVersion, memberId, memberVariant);
  }

  @Override
  public Optional<Guard> lock(
      String groupRef, long groupVersion, String memberModelRef, String memberVariant) {
    UUID groupId = Uuids.parseCanonical(groupRef, "groupRef");
    UUID memberId = Uuids.parseCanonical(memberModelRef, "memberModelRef");
    UUID ownerUserId = groupOwner(groupId);
    if (ownerUserId == null) {
      return Optional.empty();
    }
    return REPOSITORY
        .lock(ownerUserId, sql, groupId, groupVersion, memberId, memberVariant)
        .map(repositoryGuard -> repositoryGuard::freeze);
  }

  private UUID groupOwner(UUID groupId) {
    return sql.queryOne(
            "select owner_user_id from model where id = ? and kind = 'GROUP'",
            (rs, rowNumber) -> rs.getObject(1, UUID.class),
            groupId)
        .orElse(null);
  }
}
