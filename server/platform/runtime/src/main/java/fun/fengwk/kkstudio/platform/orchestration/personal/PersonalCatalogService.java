package fun.fengwk.kkstudio.platform.orchestration.personal;

import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.platform.catalog.ProviderService;
import fun.fengwk.kkstudio.platform.catalog.dto.ModelDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.ModelGroupDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.ModelUpdateDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.ProviderDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.ProviderUpdateDTO;
import fun.fengwk.kkstudio.platform.catalog.model.ModelService;

import java.util.List;
import java.util.Objects;
import java.util.function.Function;

/** Resolve owned IDs and perform name-based CAS against the same catalog snapshot. */
@Service
final class PersonalCatalogService {
  private final ProviderService providers;
  private final ModelService models;
  private final TransactionTemplate snapshot;

  PersonalCatalogService(
      ProviderService providers, ModelService models, PlatformTransactionManager transactions) {
    this.providers = providers;
    this.models = models;
    snapshot = new TransactionTemplate(transactions);
    snapshot.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
  }

  ProviderDTO provider(Long owner, Long id) {
    return owned(providers.listProviders(owner), ProviderDTO::getId, id);
  }

  ProviderDTO editProvider(Long owner, Long id, ProviderUpdateDTO update, boolean hasBaseUrl) {
    return snapshot.execute(
        status -> {
          var current = provider(owner, id);
          if (!hasBaseUrl) {
            update.setBaseUrl(current.getBaseUrl());
          }
          if (current.getCredential().configured()
              && !Objects.equals(current.getBaseUrl(), update.getBaseUrl())) {
            throw DomainException.validation("baseUrl", "Cannot redirect a retained credential");
          }
          return providers.updateProvider(owner, current.getName(), update);
        });
  }

  List<ModelDTO> list(Long owner, boolean group) {
    return models.listModels(owner).stream()
        .filter(m -> (m instanceof ModelGroupDTO) == group)
        .toList();
  }

  ModelDTO model(Long owner, Long id, boolean group) {
    return owned(list(owner, group), ModelDTO::getId, id);
  }

  ModelDTO editModel(Long owner, Long id, boolean group, ModelUpdateDTO update) {
    return snapshot.execute(
        status -> models.updateModel(owner, model(owner, id, group).getName(), update));
  }

  static <T> T owned(List<T> rows, Function<T, Long> key, Long id) {
    return rows.stream()
        .filter(row -> id.equals(key.apply(row)))
        .findFirst()
        .orElseThrow(() -> DomainException.notFound("resource"));
  }
}
