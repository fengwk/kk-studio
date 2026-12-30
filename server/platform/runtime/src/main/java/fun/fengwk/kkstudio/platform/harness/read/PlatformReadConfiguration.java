package fun.fengwk.kkstudio.platform.harness.read;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import fun.fengwk.kkstudio.platform.storage.service.StorageBlobContentService;
import fun.fengwk.kkstudio.platform.storage.service.StorageBlobManager;
import fun.fengwk.kkstudio.platform.storage.service.StorageFileGrants;

/** 装配 Platform 资源 URI 读取器。 */
@Configuration(proxyBeanMethods = false)
public class PlatformReadConfiguration {

  @Bean
  public PlatformResourceReadGateway platformResourceReadGateway(
      PlatformResourceContentReader reader) {
    return new PlatformResourceReadGateway(reader);
  }

  @Bean
  public PlatformResourceContentReader platformResourceContentReader(
      StorageBlobManager storageBlobManager,
      StorageBlobContentService storageBlobContentService,
      PlatformTransactionManager transactionManager,
      StorageFileGrants fileGrants) {
    TransactionTemplate metadataReads = new TransactionTemplate(transactionManager);
    metadataReads.setReadOnly(true);
    return new PlatformResourceContentReader(
        storageBlobManager, storageBlobContentService, metadataReads, fileGrants);
  }
}
