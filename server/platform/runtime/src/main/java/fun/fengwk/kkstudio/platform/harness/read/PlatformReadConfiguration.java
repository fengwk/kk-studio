package fun.fengwk.kkstudio.platform.harness.read;

import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import fun.fengwk.kkstudio.platform.storage.service.SessionBlobRefManager;
import fun.fengwk.kkstudio.platform.storage.service.StorageBlobContentService;
import fun.fengwk.kkstudio.platform.storage.service.StorageBlobManager;

/** 装配 Platform 资源 URI 读取器。 */
@Configuration(proxyBeanMethods = false)
public class PlatformReadConfiguration {

  @Bean
  @ConditionalOnMissingBean
  public PlatformResourceReadGateway platformResourceReadGateway(
      PlatformResourceContentReader reader) {
    return new PlatformResourceReadGateway(reader);
  }

  @Bean
  @ConditionalOnMissingBean
  public PlatformResourceContentReader platformResourceContentReader(
      SessionBlobRefManager sessionBlobRefManager,
      StorageBlobManager storageBlobManager,
      StorageBlobContentService storageBlobContentService,
      PlatformTransactionManager transactionManager) {
    TransactionTemplate metadataReads = new TransactionTemplate(transactionManager);
    metadataReads.setReadOnly(true);
    return new PlatformResourceContentReader(
        sessionBlobRefManager, storageBlobManager, storageBlobContentService, metadataReads);
  }
}
