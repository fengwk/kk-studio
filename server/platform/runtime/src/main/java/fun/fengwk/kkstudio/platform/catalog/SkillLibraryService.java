package fun.fengwk.kkstudio.platform.catalog;

import lombok.extern.slf4j.Slf4j;
import org.jspecify.annotations.Nullable;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.hash.Sha256;
import fun.fengwk.kkstudio.common.id.IdGenerator;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentRepository;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentRepository.SkillAgentReference;
import fun.fengwk.kkstudio.platform.catalog.skill.SkillLibraryChanged;
import fun.fengwk.kkstudio.platform.catalog.skill.SkillLibraryStore;
import fun.fengwk.kkstudio.platform.catalog.skill.SkillSource;
import fun.fengwk.kkstudio.platform.catalog.skill.SkillSource.Candidate;
import fun.fengwk.kkstudio.platform.catalog.skill.SkillSource.Snapshot;
import fun.fengwk.kkstudio.platform.catalog.skill.StoredSkill;
import fun.fengwk.kkstudio.platform.catalog.skill.StoredSkillRepository;
import fun.fengwk.kkstudio.platform.catalog.skill.dto.SkillAgentDTO;
import fun.fengwk.kkstudio.platform.catalog.skill.dto.SkillChange;
import fun.fengwk.kkstudio.platform.catalog.skill.dto.SkillDTO;
import fun.fengwk.kkstudio.platform.catalog.skill.dto.SkillPreviewDTO;
import fun.fengwk.kkstudio.platform.catalog.skill.dto.SkillRemovalConfirmationDTO;
import fun.fengwk.kkstudio.platform.catalog.skill.dto.SkillRemovalDTO;
import fun.fengwk.kkstudio.platform.catalog.skill.dto.SkillRepositoryDTO;
import fun.fengwk.kkstudio.platform.catalog.skill.dto.SkillRepositoryPreviewDTO;
import fun.fengwk.kkstudio.platform.catalog.skill.dto.SkillRepositoryPreviewRequestDTO;
import fun.fengwk.kkstudio.platform.catalog.skill.dto.SkillRepositorySaveRequestDTO;
import fun.fengwk.kkstudio.platform.secret.SecretConfiguredDTO;
import fun.fengwk.kkstudio.platform.secret.SecretUpdate;
import fun.fengwk.kkstudio.platform.storage.service.StorageBlobManager;
import fun.fengwk.kkstudio.platform.storage.service.StorageUploadService;
import fun.fengwk.kkstudio.platform.storage.service.model.StorageBlob;

import java.io.ByteArrayInputStream;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * 用户技能库：预览上游、确认后把整个仓库更新到同一个提交，只保留当前版本。
 *
 * <p>读取上游和暂存技能包都在事务外完成；事务内复核版本与引用后一次写入，失败时释放暂存内容。
 */
@Slf4j
@Service
public class SkillLibraryService {

  private static final String RESOURCE = "skill_repository";

  private final SkillSource source;
  private final SkillLibraryStore store;
  private final AgentRepository agentRepository;
  private final StorageUploadService uploads;
  private final StorageBlobManager blobs;
  private final ApplicationEventPublisher events;
  private final TransactionTemplate transaction;

  private final IdGenerator idGenerator;

  public SkillLibraryService(
      SkillSource source,
      SkillLibraryStore store,
      AgentRepository agentRepository,
      StorageUploadService uploads,
      StorageBlobManager blobs,
      ApplicationEventPublisher events,
      PlatformTransactionManager transactionManager,
      IdGenerator idGenerator) {
    this.idGenerator = Objects.requireNonNull(idGenerator, "idGenerator");
    this.source = source;
    this.store = store;
    this.agentRepository = agentRepository;
    this.uploads = uploads;
    this.blobs = blobs;
    this.events = events;
    this.transaction = new TransactionTemplate(transactionManager);
  }

  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public List<SkillRepositoryDTO> list(Long owner) {
    Map<Long, List<StoredSkill>> skills =
        store.skills(owner).stream().collect(Collectors.groupingBy(StoredSkill::repositoryId));
    return store.repositories(owner).stream()
        .map(repository -> toDto(repository, skills.getOrDefault(repository.id(), List.of())))
        .toList();
  }

  public SkillRepositoryPreviewDTO preview(Long owner, SkillRepositoryPreviewRequestDTO request) {
    Connection connection =
        connect(
            owner,
            request.repositoryId(),
            request.repository(),
            request.branch(),
            request.accessToken());
    Snapshot snapshot = read(connection);
    Map<String, StoredSkill> removed = installed(owner, connection.current());
    Map<Long, List<SkillAgentDTO>> agents = agentsBySkill(owner, removed.values());
    List<SkillPreviewDTO> skills = new ArrayList<>();
    for (Candidate candidate : snapshot.skills()) {
      StoredSkill skill = removed.remove(candidate.path());
      SkillChange change =
          skill == null
              ? SkillChange.AVAILABLE
              : contentChanged(skill, candidate) ? SkillChange.CHANGED : SkillChange.UNCHANGED;
      skills.add(
          new SkillPreviewDTO(
              skill == null ? null : skill.id(),
              candidate.path(),
              candidate.name(),
              candidate.description(),
              change,
              skill == null ? List.of() : agents.get(skill.id())));
    }
    for (StoredSkill skill : removed.values()) {
      skills.add(
          new SkillPreviewDTO(
              skill.id(),
              skill.path(),
              skill.name(),
              skill.description(),
              SkillChange.REMOVED,
              agents.get(skill.id())));
    }
    StoredSkillRepository current = connection.current();
    return new SkillRepositoryPreviewDTO(
        current == null ? null : current.id(),
        snapshot.repository(),
        snapshot.branch(),
        snapshot.commit(),
        current == null ? null : current.version(),
        skills);
  }

  /**
   * 创建或更新仓库；已有仓库的空选择会删除仓库。
   *
   * @return 保存后的仓库；删除时为空
   */
  public Optional<SkillRepositoryDTO> save(Long owner, SkillRepositorySaveRequestDTO request) {
    if (request.selectedPaths() == null) {
      throw DomainException.validation(RESOURCE, "selectedPaths is required");
    }
    Map<Long, Set<Long>> confirmed = confirmedRemovals(request.confirmedRemovals());
    Connection connection =
        connect(
            owner,
            request.repositoryId(),
            request.repository(),
            request.branch(),
            request.accessToken());
    StoredSkillRepository current = connection.current();
    if (current != null) {
      if (request.expectedVersion() == null) {
        throw DomainException.validation(RESOURCE, "expectedVersion is required");
      }
      requireVersion(current, request.expectedVersion());
    }
    if (request.selectedPaths().isEmpty()) {
      if (current == null) {
        throw DomainException.validation(RESOURCE, "select at least one skill");
      }
      transaction.executeWithoutResult(status -> delete(owner, current, confirmed));
      return Optional.empty();
    }

    if (request.commitId() == null) {
      throw DomainException.validation(RESOURCE, "commitId is required");
    }
    Snapshot snapshot = read(connection);
    if (!snapshot.commit().equals(request.commitId())) {
      throw DomainException.conflict(
          "SKILL_REPOSITORY_CHANGED", "the repository has a newer commit; preview it again");
    }
    Map<String, Candidate> selected = select(snapshot, request.selectedPaths());
    Map<String, StoredSkill> installed = installed(owner, current);
    Map<String, Long> staged = new LinkedHashMap<>();
    try {
      for (Candidate candidate : selected.values()) {
        StoredSkill skill = installed.get(candidate.path());
        if (skill == null || contentChanged(skill, candidate)) {
          staged.put(candidate.path(), stage(candidate));
        }
      }
      return Optional.of(
          transaction.execute(
              status -> apply(owner, connection, snapshot, selected, staged, confirmed)));
    } catch (RuntimeException failure) {
      staged.values().forEach(this::discard);
      throw failure;
    }
  }

  private SkillRepositoryDTO apply(
      Long owner,
      Connection connection,
      Snapshot snapshot,
      Map<String, Candidate> selected,
      Map<String, Long> staged,
      Map<Long, Set<Long>> confirmed) {
    store.lockLibrary(owner);
    StoredSkillRepository current = connection.current();
    Long repositoryId;
    if (current == null) {
      if (store.repositoryExists(owner, snapshot.repository())) {
        throw DomainException.duplicate(RESOURCE, "skill repository already exists", null);
      }
      repositoryId = idGenerator.nextId();
      store.insertRepository(owner, repositoryId, snapshot, connection.accessToken());
    } else {
      requireUnchanged(owner, current);
      repositoryId = current.id();
      store.updateRepository(owner, repositoryId, snapshot, connection.accessToken());
    }
    requireAvailableNames(owner, repositoryId, selected.values());

    Map<String, StoredSkill> installed = installed(owner, current);
    List<StoredSkill> removed =
        installed.values().stream().filter(skill -> !selected.containsKey(skill.path())).toList();
    removeSkills(owner, removed, confirmed);
    List<BlobChange> blobChanges = new ArrayList<>();
    removed.forEach(skill -> blobChanges.add(new BlobChange(skill.blobId(), null)));

    uploads.lockUploads(staged.values());
    boolean refreshInstalled = false;
    for (Map.Entry<String, Long> upload : staged.entrySet()) {
      Candidate candidate = selected.get(upload.getKey());
      Long blobId = uploads.lockReady(upload.getValue()).blobId();
      blobChanges.add(new BlobChange(blobId, upload.getValue()));
      StoredSkill skill = installed.get(candidate.path());
      if (skill == null) {
        store.insertSkill(owner, repositoryId, candidate, blobId);
      } else {
        store.updateSkill(owner, skill.id(), candidate, blobId);
        blobChanges.add(new BlobChange(skill.blobId(), null));
        refreshInstalled = true;
      }
    }
    applyBlobChanges(blobChanges);
    if (refreshInstalled || !removed.isEmpty()) {
      events.publishEvent(new SkillLibraryChanged(owner, refreshInstalled));
    }
    StoredSkillRepository saved = store.repository(owner, repositoryId).orElseThrow();
    return toDto(saved, installed(owner, saved).values());
  }

  private void delete(Long owner, StoredSkillRepository current, Map<Long, Set<Long>> confirmed) {
    store.lockLibrary(owner);
    requireUnchanged(owner, current);
    Collection<StoredSkill> removed = installed(owner, current).values();
    removeSkills(owner, removed, confirmed);
    store.deleteRepository(owner, current.id());
    applyBlobChanges(removed.stream().map(skill -> new BlobChange(skill.blobId(), null)).toList());
    events.publishEvent(new SkillLibraryChanged(owner, false));
  }

  /**
   * 复核删除清单与引用后删除技能。
   *
   * <p>先锁 Agent 再锁技能，与 Agent 写入的顺序一致；技能锁定后不会再出现新引用，此时重读的引用必须与确认内容完全一致。
   */
  private void removeSkills(
      Long owner, Collection<StoredSkill> removed, Map<Long, Set<Long>> confirmed) {
    Set<Long> agentIds =
        confirmed.values().stream().flatMap(Set::stream).collect(Collectors.toSet());
    agentRepository.lockSkillReferences(owner, agentIds);
    List<Long> skillIds = removed.stream().map(StoredSkill::id).toList();
    store.lockSkills(owner, skillIds);
    Map<Long, List<SkillAgentDTO>> agents = agentsBySkill(owner, removed);
    Map<Long, Set<Long>> actual = new HashMap<>();
    agents.forEach(
        (skillId, references) ->
            actual.put(
                skillId, references.stream().map(SkillAgentDTO::id).collect(Collectors.toSet())));
    if (!actual.equals(confirmed)) {
      List<SkillRemovalDTO> removals =
          removed.stream()
              .map(skill -> new SkillRemovalDTO(skill.id(), skill.name(), agents.get(skill.id())))
              .toList();
      throw DomainException.conflict(
          "SKILL_REMOVAL_NOT_CONFIRMED",
          "confirm the skills to delete and the agents using them",
          Map.of("removals", removals));
    }
    agentRepository.removeSkillReferences(owner, skillIds, agentIds);
    store.deleteSkills(owner, skillIds);
  }

  private void requireAvailableNames(
      Long owner, Long repositoryId, Collection<Candidate> selected) {
    Set<String> taken =
        store.skills(owner).stream()
            .filter(skill -> !skill.repositoryId().equals(repositoryId))
            .map(StoredSkill::name)
            .collect(Collectors.toSet());
    for (Candidate candidate : selected) {
      if (taken.contains(candidate.name())) {
        throw DomainException.duplicate(
            "skill", "skill name already exists in another repository: " + candidate.name(), null);
      }
    }
  }

  /** 先按数据库顺序一次锁定全部引用 Blob，再先保留后释放，避免共享相同内容的并发保存互相死锁。 */
  private void applyBlobChanges(List<BlobChange> changes) {
    blobs.lockBlobs(changes.stream().map(BlobChange::blobId).distinct().toList());
    List<BlobChange> retained = new ArrayList<>();
    List<BlobChange> released = new ArrayList<>();
    for (BlobChange change : changes) {
      if (change.uploadId() == null) {
        released.add(change);
      } else {
        retained.add(change);
      }
    }
    for (BlobChange change : retained) {
      blobs.retain(change.blobId());
      uploads.delete(change.uploadId());
    }
    for (BlobChange change : released) {
      blobs.release(change.blobId());
    }
  }

  private Long stage(Candidate candidate) {
    byte[] archive = candidate.archive();
    return uploads
        .stage("skill.zip", "application/zip", new ByteArrayInputStream(archive), archive.length)
        .uploadId();
  }

  /** 尽早释放未使用的暂存内容；失败时由上传过期清理兜底。 */
  private void discard(Long uploadId) {
    try {
      uploads.delete(uploadId);
    } catch (RuntimeException error) {
      log.warn(
          "failed to release staged skill upload {}: {}",
          uploadId,
          error.getClass().getSimpleName());
    }
  }

  /** 已保存的令牌只会与已保存的地址一起使用，因此已有仓库不接受其他地址。 */
  private Connection connect(
      Long owner,
      @Nullable Long repositoryId,
      @Nullable String repository,
      @Nullable String branch,
      @Nullable SecretUpdate accessToken) {
    if (repositoryId == null) {
      if (repository == null) {
        throw DomainException.validation(RESOURCE, "repository is required");
      }
      if (accessToken != null && accessToken.operation() != SecretUpdate.Operation.SET) {
        throw DomainException.validation(
            RESOURCE, "accessToken must use the SET operation for a new repository");
      }
      return new Connection(
          null,
          repository,
          branch == null || branch.isEmpty() ? null : branch,
          accessToken == null ? null : accessToken.value());
    }
    StoredSkillRepository current =
        store.repository(owner, repositoryId).orElseThrow(() -> DomainException.notFound(RESOURCE));
    if (repository != null && !repository.equals(current.repository())) {
      throw DomainException.conflict(
          "SKILL_REPOSITORY_ADDRESS_IMMUTABLE", "the repository address cannot be changed");
    }
    String token =
        accessToken == null
            ? current.accessToken()
            : switch (accessToken.operation()) {
              case KEEP -> current.accessToken();
              case SET -> accessToken.value();
              case CLEAR -> null;
            };
    return new Connection(
        current,
        current.repository(),
        branch == null || branch.isEmpty() ? current.branch() : branch,
        token);
  }

  private Snapshot read(Connection connection) {
    return source.read(connection.repository(), connection.branch(), connection.accessToken());
  }

  private void requireUnchanged(Long owner, StoredSkillRepository expected) {
    StoredSkillRepository actual =
        store
            .repository(owner, expected.id())
            .orElseThrow(() -> DomainException.notFound(RESOURCE));
    requireVersion(actual, expected.version());
  }

  private static void requireVersion(StoredSkillRepository repository, long expected) {
    if (repository.version() != expected) {
      throw DomainException.versionConflict(RESOURCE, expected, repository.version());
    }
  }

  private static Map<String, Candidate> select(Snapshot snapshot, List<String> paths) {
    Map<String, Candidate> candidates =
        snapshot.skills().stream().collect(Collectors.toMap(Candidate::path, Function.identity()));
    Map<String, Candidate> selected = new LinkedHashMap<>();
    for (String path : paths) {
      Candidate candidate = candidates.get(path);
      if (candidate == null) {
        throw DomainException.validation(
            RESOURCE, "selected skill is not in the repository: " + path);
      }
      if (selected.put(path, candidate) != null) {
        throw DomainException.validation(RESOURCE, "selectedPaths must not contain duplicates");
      }
    }
    return selected;
  }

  private static Map<Long, Set<Long>> confirmedRemovals(
      @Nullable List<SkillRemovalConfirmationDTO> removals) {
    Map<Long, Set<Long>> confirmed = new HashMap<>();
    for (SkillRemovalConfirmationDTO removal :
        removals == null ? List.<SkillRemovalConfirmationDTO>of() : removals) {
      if (removal == null || removal.skillId() == null || removal.agentIds() == null) {
        throw DomainException.validation(
            RESOURCE, "confirmedRemovals entries require skillId and agentIds");
      }
      Set<Long> agents = new HashSet<>(removal.agentIds());
      if (agents.contains(null)
          || agents.size() != removal.agentIds().size()
          || confirmed.put(removal.skillId(), agents) != null) {
        throw DomainException.validation(
            RESOURCE, "confirm each skill and each of its agents exactly once");
      }
    }
    return confirmed;
  }

  /** 仓库的已选技能，按路径索引并保持路径顺序；新仓库为空。 */
  private Map<String, StoredSkill> installed(
      Long owner, @Nullable StoredSkillRepository repository) {
    Map<String, StoredSkill> installed = new LinkedHashMap<>();
    if (repository != null) {
      for (StoredSkill skill : store.skills(owner)) {
        if (skill.repositoryId().equals(repository.id())) {
          installed.put(skill.path(), skill);
        }
      }
    }
    return installed;
  }

  /** 事务外读取：Blob 可能刚被并发更新回收，此时按有变化处理，保存仍由版本复核裁决。 */
  private boolean contentChanged(StoredSkill skill, Candidate candidate) {
    StorageBlob blob = blobs.getBlob(skill.blobId());
    return blob == null || !blob.getSha256().equals(Sha256.hex(candidate.archive()));
  }

  /** 每个传入技能都有条目，没有引用时为空列表。 */
  private Map<Long, List<SkillAgentDTO>> agentsBySkill(Long owner, Collection<StoredSkill> skills) {
    Map<Long, List<SkillAgentDTO>> agents = new HashMap<>();
    skills.forEach(skill -> agents.put(skill.id(), new ArrayList<>()));
    for (SkillAgentReference reference : agentRepository.skillReferences(owner, agents.keySet())) {
      agents
          .get(reference.skillId())
          .add(new SkillAgentDTO(reference.agentId(), reference.agentName()));
    }
    return agents;
  }

  private static SkillRepositoryDTO toDto(
      StoredSkillRepository repository, Collection<StoredSkill> skills) {
    return new SkillRepositoryDTO(
        repository.id(),
        repository.repository(),
        repository.branch(),
        SecretConfiguredDTO.of(repository.accessToken() != null),
        repository.commitId(),
        repository.version(),
        skills.stream()
            .map(skill -> new SkillDTO(skill.id(), skill.path(), skill.name(), skill.description()))
            .toList(),
        repository.createdAt(),
        repository.updatedAt());
  }

  /** 本次读取使用的地址与凭据；不进入日志。 */
  private record Connection(
      @Nullable StoredSkillRepository current,
      String repository,
      @Nullable String branch,
      @Nullable String accessToken) {

    @Override
    public String toString() {
      return "Connection[<redacted>]";
    }
  }

  /** {@code uploadId} 非空表示从上传接手该 Blob，为空表示释放技能原来的引用。 */
  private record BlobChange(Long blobId, @Nullable Long uploadId) {}
}
