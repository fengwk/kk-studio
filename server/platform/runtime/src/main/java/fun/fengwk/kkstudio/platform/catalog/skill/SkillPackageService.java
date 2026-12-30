package fun.fengwk.kkstudio.platform.catalog.skill;

import org.jspecify.annotations.Nullable;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.id.IdGenerator;
import fun.fengwk.kkstudio.platform.catalog.skill.SkillPackageStore.Stored;
import fun.fengwk.kkstudio.platform.catalog.skill.SkillSource.Snapshot;
import fun.fengwk.kkstudio.platform.catalog.skill.dto.SkillPackageDTO;
import fun.fengwk.kkstudio.platform.catalog.skill.dto.SkillPackagePreviewDTO;
import fun.fengwk.kkstudio.platform.catalog.skill.dto.SkillPackagePreviewRequestDTO;
import fun.fengwk.kkstudio.platform.catalog.skill.dto.SkillPackageSaveRequestDTO;
import fun.fengwk.kkstudio.platform.catalog.skill.dto.SkillPreviewDTO;
import fun.fengwk.kkstudio.platform.environment.dto.DaemonConfigProtocolMapper;
import fun.fengwk.kkstudio.platform.secret.SecretUpdate;
import fun.fengwk.kkstudio.platform.storage.service.StorageBlobManager;
import fun.fengwk.kkstudio.platform.storage.service.StorageUploadService;

import java.io.ByteArrayInputStream;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** 仅手动预览和保存访问 Git。暂存后在短事务内复核版本、替换包和转移引用。 */
@Service
public class SkillPackageService {
  private static final String RESOURCE = "skill_package";
  private final SkillSource source;
  private final SkillPackageStore store;
  private final StorageUploadService uploads;
  private final StorageBlobManager blobs;
  private final TransactionTemplate tx;
  private final IdGenerator ids;
  private final ApplicationEventPublisher events;

  SkillPackageService(
      SkillSource source,
      SkillPackageStore store,
      StorageUploadService uploads,
      StorageBlobManager blobs,
      PlatformTransactionManager transactions,
      IdGenerator ids,
      ApplicationEventPublisher events) {
    this.source = source;
    this.store = store;
    this.uploads = uploads;
    this.blobs = blobs;
    this.tx = new TransactionTemplate(transactions);
    this.ids = ids;
    this.events = events;
  }

  public List<SkillPackageDTO> list(Long owner) {
    return store.list(owner);
  }

  public SkillPackageDTO get(Long owner, Long id) {
    return store.require(owner, id, false).dto();
  }

  public SkillPackagePreviewDTO preview(Long owner, SkillPackagePreviewRequestDTO request) {
    Stored current =
        request.packageId() == null ? null : store.require(owner, request.packageId(), false);
    var selection = SkillSelection.of(request.includePatterns(), current);
    Snapshot snapshot =
        read(
            current, request.repository(), request.branch(), token(current, request.accessToken()));
    return new SkillPackagePreviewDTO(
        snapshot.repository(),
        snapshot.branch(),
        snapshot.commit(),
        current == null ? null : current.dto().version(),
        selection.patterns(),
        snapshot.skills().stream()
            .map(
                c ->
                    new SkillPreviewDTO(
                        c.path(), c.name(), c.description(), selection.includes(c.name())))
            .toList());
  }

  public SkillPackageDTO save(Long owner, SkillPackageSaveRequestDTO request) {
    String name = request.name();
    if ("builtin".equalsIgnoreCase(name)) {
      throw DomainException.validation("name", "builtin is reserved");
    }
    try {
      AgentSkillNames.require(name);
    } catch (IllegalArgumentException e) {
      throw DomainException.validation("name", e.getMessage());
    }
    String description = request.description() == null ? "" : request.description();
    if (description.length() > 4096
        || description.indexOf(0) >= 0
        || request.commitId() == null
        || !request.commitId().matches("[0-9a-f]{40}([0-9a-f]{24})?")) {
      throw DomainException.validation(RESOURCE, "invalid description or commitId");
    }
    boolean create = request.packageId() == null;
    if (create != (request.expectedVersion() == null)) {
      throw DomainException.validation(RESOURCE, "expectedVersion required only for updates");
    }
    Long id = create ? ids.nextId() : request.packageId();
    Stored current = create ? null : requireVersion(owner, id, request.expectedVersion(), false);
    var selection = SkillSelection.of(request.includePatterns(), current);
    var env = environment(current, request.env());
    String token = token(current, request.accessToken());
    Snapshot snapshot = read(current, request.repository(), request.branch(), token);
    if (!snapshot.commit().equals(request.commitId())) {
      throw DomainException.conflict(
          "SKILL_REPOSITORY_CHANGED", "preview the current commit again");
    }
    var selected = snapshot.skills().stream().filter(c -> selection.includes(c.name())).toList();
    if (selected.isEmpty()) {
      throw DomainException.validation("includePatterns", "select at least one skill");
    }
    byte[] data = SkillPackageArchive.build(name, description, selected);
    Long upload =
        uploads
            .stage(
                "skill-package.zip", "application/zip", new ByteArrayInputStream(data), data.length)
            .uploadId();
    try {
      return tx.execute(
          status -> {
            store.lockOwner(owner);
            if (!create) {
              requireVersion(owner, id, request.expectedVersion(), true);
            }
            Long blob = uploads.lockReady(upload).blobId();
            blobs.lockBlobs(
                current == null || blob.equals(current.blobId())
                    ? List.of(blob)
                    : List.of(blob, current.blobId()));
            SkillPackageDTO saved;
            try {
              saved =
                  store.write(
                      owner,
                      id,
                      create,
                      name,
                      description,
                      snapshot,
                      token,
                      selection.patterns(),
                      env,
                      blob);
            } catch (DuplicateKeyException duplicate) {
              throw DomainException.duplicate(
                  RESOURCE, "skill package name or repository already exists", null);
            }
            blobs.retain(blob);
            uploads.delete(upload);
            if (current != null) {
              blobs.release(current.blobId());
              events.publishEvent(new SkillLibraryChanged(owner, id));
            }
            return saved;
          });
    } catch (RuntimeException failure) {
      try {
        uploads.delete(upload);
      } catch (RuntimeException cleanup) {
        failure.addSuppressed(cleanup);
      }
      throw failure;
    }
  }

  public void delete(Long owner, Long id, long expectedVersion) {
    tx.executeWithoutResult(
        status -> {
          store.lockOwner(owner);
          Stored current = requireVersion(owner, id, expectedVersion, true);
          try {
            store.delete(owner, id);
          } catch (DataIntegrityViolationException referenced) {
            throw DomainException.conflict(
                "SKILL_PACKAGE_IN_USE", "unbind the package before deleting it");
          }
          blobs.release(current.blobId());
        });
  }

  private Stored requireVersion(Long owner, Long id, long expected, boolean lock) {
    Stored row = store.require(owner, id, lock);
    if (row.dto().version() != expected) {
      throw DomainException.versionConflict(RESOURCE, expected, row.dto().version());
    }
    return row;
  }

  private Snapshot read(
      @Nullable Stored current,
      @Nullable String repository,
      @Nullable String branch,
      @Nullable String token) {
    if (current != null) {
      if (repository != null && !repository.equals(current.dto().repository())) {
        throw DomainException.conflict(
            "SKILL_REPOSITORY_ADDRESS_IMMUTABLE", "repository cannot change");
      }
      repository = current.dto().repository();
      if (branch == null || branch.isEmpty()) {
        branch = current.dto().branch();
      }
    }
    if (repository == null) {
      throw DomainException.validation("repository", "repository is required");
    }
    return source.read(repository, branch, token);
  }

  private static @Nullable String token(@Nullable Stored current, @Nullable SecretUpdate update) {
    if (current == null && update != null && update.operation() != SecretUpdate.Operation.SET) {
      throw DomainException.validation("accessToken", "new token requires SET");
    }
    if (update == null || update.operation() == SecretUpdate.Operation.KEEP) {
      return current == null ? null : current.token();
    }
    return update.value();
  }

  private static Map<String, String> environment(
      @Nullable Stored current, @Nullable Map<String, SecretUpdate> updates) {
    Map<String, String> env = new HashMap<>();
    if (current != null) {
      env.putAll(current.env());
    }
    if (updates != null) {
      updates.forEach(
          (key, update) -> {
            if (key == null
                || !key.matches("[A-Za-z_][A-Za-z0-9_]{0,127}")
                || update == null
                || (update.value() != null && update.value().indexOf(0) >= 0)) {
              throw DomainException.validation("env", "invalid environment variable");
            }
            switch (update.operation()) {
              case SET -> env.put(key, update.value());
              case CLEAR -> env.remove(key);
              case KEEP -> {
                if (!env.containsKey(key)) {
                  throw DomainException.validation("env", "missing environment variable");
                }
              }
            }
          });
    }
    try {
      DaemonConfigProtocolMapper.validateProcessVariables(env);
    } catch (IllegalArgumentException invalid) {
      throw DomainException.validation("env", invalid.getMessage());
    }
    return env;
  }
}
