package fun.fengwk.kkstudio.platform.harness.builtin.store;

import org.springframework.jdbc.core.RowMapper;

import fun.fengwk.kkstudio.harness.builtin.port.store.ModelGroupCooldowns;
import fun.fengwk.kkstudio.platform.catalog.model.FrozenModelIdentity;
import fun.fengwk.kkstudio.platform.catalog.model.GroupCooldownRepository;
import fun.fengwk.kkstudio.platform.harness.store.PostgresqlHarnessTransaction;

import java.time.Instant;
import java.util.Optional;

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
      String groupName, long groupVersion, String memberModelName, String memberVariant) {
    FrozenModelIdentity group = FrozenModelIdentity.decode(groupName);
    FrozenModelIdentity member = FrozenModelIdentity.decode(memberModelName);
    requireSameOwner(group, member);
    return REPOSITORY.isCooling(
        group.ownerUserId(), sql, group.assetId(), groupVersion, member.assetId(), memberVariant);
  }

  @Override
  public Optional<Guard> lock(
      String groupName, long groupVersion, String memberModelName, String memberVariant) {
    FrozenModelIdentity group = FrozenModelIdentity.decode(groupName);
    FrozenModelIdentity member = FrozenModelIdentity.decode(memberModelName);
    requireSameOwner(group, member);
    return REPOSITORY
        .lock(
            group.ownerUserId(),
            sql,
            group.assetId(),
            groupVersion,
            member.assetId(),
            memberVariant)
        .map(repositoryGuard -> repositoryGuard::freeze);
  }

  private static void requireSameOwner(FrozenModelIdentity group, FrozenModelIdentity member) {
    if (!group.ownerUserId().equals(member.ownerUserId())) {
      throw new IllegalArgumentException("model group and member owners do not match");
    }
  }
}
