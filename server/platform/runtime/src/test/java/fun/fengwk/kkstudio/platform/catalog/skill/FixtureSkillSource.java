package fun.fengwk.kkstudio.platform.catalog.skill;

import org.jspecify.annotations.Nullable;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import fun.fengwk.kkstudio.common.error.DomainException;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/** 本地上游：按规范地址返回预设提交，并记录每次读取使用的坐标。 */
class FixtureSkillSource implements SkillSource {

  record Read(String repository, @Nullable String branch, @Nullable String token) {}

  private final Map<String, Snapshot> snapshots = new ConcurrentHashMap<>();
  final List<Read> reads = new CopyOnWriteArrayList<>();
  volatile Runnable afterRead = () -> {};

  void publish(String repository, String commit, Candidate... skills) {
    snapshots.put(repository, new Snapshot(repository, "main", commit, List.of(skills)));
  }

  void reset() {
    snapshots.clear();
    reads.clear();
    afterRead = () -> {};
  }

  @Override
  public Snapshot read(String repository, @Nullable String branch, @Nullable String token) {
    if (TransactionSynchronizationManager.isActualTransactionActive()) {
      throw new IllegalStateException("upstream must be read outside a transaction");
    }
    reads.add(new Read(repository, branch, token));
    Snapshot snapshot = snapshots.get(repository);
    if (snapshot == null) {
      throw DomainException.unavailable("SKILL_SOURCE_UNAVAILABLE", "repository is unavailable");
    }
    afterRead.run();
    return new Snapshot(
        snapshot.repository(),
        branch == null ? snapshot.branch() : branch,
        snapshot.commit(),
        snapshot.skills());
  }
}
