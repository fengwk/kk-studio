package fun.fengwk.kkstudio.platform.catalog;

import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.id.IdGenerator;
import fun.fengwk.kkstudio.harness.api.retry.ModelHttpErrorPolicy;
import fun.fengwk.kkstudio.harness.model.provider.ProviderEndpoint;
import fun.fengwk.kkstudio.harness.model.provider.ProviderType;
import fun.fengwk.kkstudio.harness.model.provider.impl.ProviderModelDiscovery;
import fun.fengwk.kkstudio.platform.catalog.dto.ProviderCreateDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.ProviderDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.ProviderUpdateDTO;
import fun.fengwk.kkstudio.platform.catalog.model.ModelRepository;
import fun.fengwk.kkstudio.platform.catalog.model.ModelRuntimeConfigParser;
import fun.fengwk.kkstudio.platform.catalog.model.ModelService;
import fun.fengwk.kkstudio.platform.catalog.provider.Provider;
import fun.fengwk.kkstudio.platform.catalog.provider.ProviderRepository;
import fun.fengwk.kkstudio.platform.catalog.support.AgentEditableSupport;
import fun.fengwk.kkstudio.platform.secret.SecretConfiguredDTO;
import fun.fengwk.kkstudio.platform.secret.SecretUpdate;

import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * User-owned Provider CRUD with normalized inputs, owner-scoped uniqueness and versioned mutations.
 *
 * <p>Public DTOs never carry credentials. Name and provider type are immutable while a provider
 * exists.
 */
@Service
public class ProviderService {

  private static final String RESOURCE = "provider";
  private static final int NAME_MAX_LENGTH = 64;
  private static final int BASE_URL_MAX_LENGTH = 512;
  private static final int CREDENTIAL_MAX_LENGTH = 512;

  private final ProviderRepository repository;
  private final AgentEditableSupport editableSupport;
  private final ProviderModelDiscovery modelDiscovery;
  private final ModelRepository modelRepository;
  private final ModelRuntimeConfigParser modelConfigParser;

  private final IdGenerator idGenerator;

  public ProviderService(
      ProviderRepository repository,
      AgentEditableSupport editableSupport,
      ProviderModelDiscovery modelDiscovery,
      ModelRepository modelRepository,
      ModelRuntimeConfigParser modelConfigParser,
      IdGenerator idGenerator) {
    this.idGenerator = Objects.requireNonNull(idGenerator, "idGenerator");
    this.repository = repository;
    this.editableSupport = editableSupport;
    this.modelDiscovery = modelDiscovery;
    this.modelRepository = modelRepository;
    this.modelConfigParser = modelConfigParser;
  }

  public List<ProviderDTO> listProviders(Long ownerUserId) {
    return repository.listAll(ownerUserId).stream().map(this::toDto).toList();
  }

  @Transactional
  public ProviderDTO createProvider(Long ownerUserId, ProviderCreateDTO createDTO) {
    if (createDTO == null) {
      throw DomainException.validation(RESOURCE, RESOURCE + " body must not be null");
    }
    Mutation mutation = mutation(createDTO, null);
    return insertProvider(ownerUserId, mutation, createCredential(createDTO.getCredential()));
  }

  /** 基于 (name, {@code updateDTO.expectedVersion}) 的原子 CAS 整体替换；凭据按 {@link SecretUpdate} 三态处理。 */
  @Transactional
  public ProviderDTO updateProvider(Long ownerUserId, String name, ProviderUpdateDTO updateDTO) {
    if (updateDTO == null) {
      throw DomainException.validation(RESOURCE, RESOURCE + " body must not be null");
    }
    Long expected = updateDTO.getExpectedVersion();
    if (expected == null) {
      throw DomainException.validation(RESOURCE, "expectedVersion is required");
    }
    Provider provider = repository.getByNameForUpdate(ownerUserId, name);
    if (provider == null) {
      throw DomainException.notFound(RESOURCE);
    }
    ensureExpectedVersion(provider, expected);
    String credential = applyCredential(updateDTO.getCredential(), provider.credential());
    Mutation mutation = mutation(updateDTO, provider.providerType());
    validateRetainedModels(ownerUserId, provider, mutation);
    return persistUpdate(ownerUserId, applyEdits(provider, mutation, credential), expected);
  }

  /** 目标为该 Provider 的单模型写入先获取同一 Provider 行锁；这里无需锁模型。 */
  private void validateRetainedModels(Long ownerUserId, Provider current, Mutation mutation) {
    if (Objects.equals(current.baseUrl(), mutation.baseUrl())) {
      return;
    }
    for (var model : modelRepository.listByProvider(ownerUserId, current.id())) {
      ModelService.validateVariantCapabilities(
          current.name(),
          current.providerType(),
          mutation.baseUrl(),
          model.modelId(),
          modelConfigParser.decode(model.configJson()));
    }
  }

  /** 按写入规则校验导入配置，并将规范化的 baseUrl 写回供规划和出站检查使用，不写入数据库。 */
  public void validateImport(ProviderCreateDTO spec) {
    if (spec == null) {
      throw DomainException.validation(RESOURCE, RESOURCE + " body must not be null");
    }
    spec.setBaseUrl(mutation(spec, null).baseUrl());
  }

  /** Owner-scoped CAS delete; reject while a model references this provider. */
  @Transactional
  public void deleteProvider(Long ownerUserId, String name, long expected) {
    Provider provider = repository.getByNameForUpdate(ownerUserId, name);
    if (provider == null) {
      throw DomainException.notFound(RESOURCE);
    }
    ensureExpectedVersion(provider, expected);
    if (!modelRepository.listByProvider(ownerUserId, provider.id()).isEmpty()) {
      throw DomainException.inUse(RESOURCE, RESOURCE + " in use by models: " + name);
    }
    if (!repository.deleteById(ownerUserId, provider.id(), expected)) {
      throw casFailure(ownerUserId, name, expected);
    }
  }

  /** 用已保存的连接配置向 Provider 查询当前公布的模型 id（去重排序）。不在事务内：先读取配置，再发起有超时的上游请求。 */
  public List<String> listRemoteModelIds(Long ownerUserId, String name) {
    Provider provider = requireProvider(ownerUserId, name);
    try {
      return modelDiscovery.listModelIds(
          provider.providerType(), provider.baseUrl(), provider.credential());
    } catch (ProviderModelDiscovery.InvalidCredentialHeader invalid) {
      throw DomainException.validationFields(
          RESOURCE, invalid.getMessage(), Map.of("credential", "invalid HTTP header value"));
    } catch (IllegalArgumentException invalid) {
      throw DomainException.validation(RESOURCE, invalid.getMessage());
    } catch (ProviderModelDiscovery.Failure failure) {
      throw DomainException.upstream(RESOURCE, failure.getMessage());
    }
  }

  private ProviderDTO insertProvider(Long ownerUserId, Mutation mutation, String credential) {
    Provider provider =
        Provider.builder()
            .id(idGenerator.nextId())
            .ownerUserId(ownerUserId)
            .name(mutation.name())
            .description(mutation.description())
            .providerType(mutation.providerType())
            .baseUrl(mutation.baseUrl())
            .credential(credential)
            .modelCallTimeoutMillis(mutation.modelCallTimeoutMillis())
            .modelCallIdleTimeoutMillis(mutation.modelCallIdleTimeoutMillis())
            .httpRetryPolicy(mutation.httpRetryPolicy())
            .build();
    try {
      if (!repository.create(provider)) {
        throw new IllegalStateException("create provider failed");
      }
    } catch (DuplicateKeyException error) {
      // The owner-scoped unique constraint arbitrates same-name creation races.
      throw DomainException.duplicate(
          RESOURCE, "provider name already exists: " + provider.name(), error);
    }
    return toDto(repository.getById(ownerUserId, provider.id()));
  }

  private ProviderDTO persistUpdate(Long ownerUserId, Provider provider, long expected) {
    if (!repository.updateById(provider, expected)) {
      throw casFailure(ownerUserId, provider.name(), expected);
    }
    return toDto(repository.getById(ownerUserId, provider.id()));
  }

  /** CAS 落空后重读：行已消失为未找到，否则为版本冲突。 */
  private RuntimeException casFailure(Long ownerUserId, String name, long expected) {
    Provider reread = repository.getByName(ownerUserId, name);
    if (reread == null) {
      return DomainException.notFound(RESOURCE);
    }
    return DomainException.versionConflict(RESOURCE, expected, reread.version());
  }

  private Provider requireProvider(Long ownerUserId, String name) {
    Provider provider = repository.getByName(ownerUserId, name);
    if (provider == null) {
      throw DomainException.notFound(RESOURCE);
    }
    return provider;
  }

  private static void ensureExpectedVersion(Provider provider, long expected) {
    if (provider.version() != expected) {
      throw DomainException.versionConflict(RESOURCE, expected, provider.version());
    }
  }

  private Provider applyEdits(Provider provider, Mutation mutation, String credential) {
    return provider.toBuilder()
        .description(mutation.description())
        .baseUrl(mutation.baseUrl())
        .credential(credential)
        .modelCallTimeoutMillis(mutation.modelCallTimeoutMillis())
        .modelCallIdleTimeoutMillis(mutation.modelCallIdleTimeoutMillis())
        .httpRetryPolicy(mutation.httpRetryPolicy())
        .build();
  }

  private static String applyCredential(SecretUpdate update, String current) {
    if (update == null) {
      throw DomainException.validation(RESOURCE, "credential is required");
    }
    return switch (update.operation()) {
      case KEEP -> current;
      case CLEAR -> null;
      case SET -> validateCredential(update.value());
    };
  }

  /** 创建只接受 SET：KEEP/CLEAR 需要已有凭据，属于更新语义，在创建请求中拒绝。 */
  private static String createCredential(SecretUpdate update) {
    if (update == null) {
      return null;
    }
    if (update.operation() != SecretUpdate.Operation.SET) {
      throw DomainException.validation(RESOURCE, "credential must use the SET operation on create");
    }
    return validateCredential(update.value());
  }

  /** SecretUpdate.SET 已保证非空且无首尾空白；此处校验 Provider 的列宽。 */
  private static String validateCredential(String value) {
    if (value.codePointCount(0, value.length()) > CREDENTIAL_MAX_LENGTH) {
      String reason = "must not exceed " + CREDENTIAL_MAX_LENGTH + " characters";
      throw DomainException.validationFields(
          RESOURCE, "credential " + reason, Map.of("credential", reason));
    }
    return value;
  }

  private static DomainException typeConflict(
      String name, ProviderType current, ProviderType requested) {
    return DomainException.conflict(
        "PROVIDER_TYPE_IMMUTABLE",
        "provider "
            + name
            + " was created as "
            + current.wireValue()
            + " and cannot become "
            + requested.wireValue());
  }

  private Mutation mutation(ProviderCreateDTO properties, ProviderType fixedType) {
    String name = requireName(properties.getName());
    ProviderType providerType = properties.getProviderType();
    if (providerType == null) {
      throw DomainException.validation(RESOURCE, RESOURCE + " providerType is required");
    }
    if (fixedType != null && fixedType != providerType) {
      throw typeConflict(name, fixedType, providerType);
    }
    return mutation(
        name,
        providerType,
        properties.getDescription(),
        properties.getBaseUrl(),
        properties.getModelCallTimeoutMillis(),
        properties.getModelCallIdleTimeoutMillis(),
        properties.getModelHttpRetryStatusCodes());
  }

  private Mutation mutation(ProviderUpdateDTO properties, ProviderType existingType) {
    return mutation(
        null,
        existingType,
        properties.getDescription(),
        properties.getBaseUrl(),
        properties.getModelCallTimeoutMillis(),
        properties.getModelCallIdleTimeoutMillis(),
        properties.getModelHttpRetryStatusCodes());
  }

  private Mutation mutation(
      String canonicalName,
      ProviderType providerType,
      String rawDescription,
      String rawBaseUrl,
      Long modelCallTimeoutMillis,
      Long modelCallIdleTimeoutMillis,
      List<Integer> modelHttpRetryStatusCodes) {
    String name = canonicalName == null ? null : requireName(canonicalName);
    String description = editableSupport.trimToNull(rawDescription);
    String baseUrl = editableSupport.trimToNull(rawBaseUrl);
    editableSupport.validateMaxLength(RESOURCE, "baseUrl", baseUrl, BASE_URL_MAX_LENGTH);
    try {
      if (baseUrl != null) {
        ProviderEndpoint.parse(baseUrl);
      }
      Provider.resolveTimeoutPolicy(modelCallTimeoutMillis, modelCallIdleTimeoutMillis);
      ModelHttpErrorPolicy httpRetryPolicy =
          modelHttpRetryStatusCodes == null
              ? null
              : new ModelHttpErrorPolicy(modelHttpRetryStatusCodes);
      return new Mutation(
          name,
          description,
          providerType,
          baseUrl,
          modelCallTimeoutMillis,
          modelCallIdleTimeoutMillis,
          httpRetryPolicy);
    } catch (IllegalArgumentException error) {
      throw DomainException.validation(RESOURCE, error.getMessage());
    }
  }

  private String requireName(String name) {
    if (name == null) {
      throw DomainException.validation(RESOURCE, RESOURCE + " name must not be blank");
    }
    String canonical = name.strip();
    if (canonical.isEmpty()) {
      throw DomainException.validation(RESOURCE, RESOURCE + " name must not be blank");
    }
    if (!name.equals(canonical)) {
      throw DomainException.validation(
          RESOURCE, RESOURCE + " name must not contain surrounding whitespace");
    }
    if (canonical.indexOf('/') >= 0) {
      throw DomainException.validation(RESOURCE, RESOURCE + " name must not contain '/'");
    }
    editableSupport.validateMaxLength(RESOURCE, "name", canonical, NAME_MAX_LENGTH);
    return canonical;
  }

  /** 将 provider 转换为不含凭据的公开 DTO。 */
  private ProviderDTO toDto(Provider provider) {
    ProviderDTO dto = new ProviderDTO();
    dto.setId(provider.id());
    dto.setName(provider.name());
    dto.setDescription(provider.description());
    dto.setProviderType(provider.providerType());
    dto.setBaseUrl(provider.baseUrl());
    dto.setCredential(
        SecretConfiguredDTO.of(provider.credential() != null && !provider.credential().isBlank()));
    var timeoutPolicy = provider.timeoutPolicy();
    dto.setModelCallTimeoutMillis(timeoutPolicy.modelCallTimeout().toMillis());
    dto.setModelCallIdleTimeoutMillis(timeoutPolicy.modelCallIdleTimeout().toMillis());
    dto.setModelHttpRetryStatusCodes(provider.httpRetryStatusCodes());
    dto.setVersion(provider.version());
    dto.setCreatedAt(provider.createdAt());
    dto.setUpdatedAt(provider.updatedAt());
    return dto;
  }

  private record Mutation(
      String name,
      String description,
      ProviderType providerType,
      String baseUrl,
      Long modelCallTimeoutMillis,
      Long modelCallIdleTimeoutMillis,
      ModelHttpErrorPolicy httpRetryPolicy) {}
}
