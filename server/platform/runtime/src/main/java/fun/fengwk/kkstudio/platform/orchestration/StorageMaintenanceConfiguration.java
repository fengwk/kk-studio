package fun.fengwk.kkstudio.platform.orchestration;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import fun.fengwk.kkstudio.platform.storage.service.StorageBlobManager;
import fun.fengwk.kkstudio.platform.storage.service.StorageMaintenanceProperties;
import fun.fengwk.kkstudio.platform.storage.service.StorageObjectCleanupService;
import fun.fengwk.kkstudio.platform.storage.service.StorageUploadService;
import fun.fengwk.kkstudio.platform.temp.TempUploadReceiptRepository;

@Configuration
public class StorageMaintenanceConfiguration {
  /** 耐久 Storage Maintenance：startup wake + 合并 wake + fixed-delay poll。 */
  @Bean
  public StorageMaintenance storageMaintenance(
      StorageUploadService storageUploadService,
      StorageBlobManager storageBlobManager,
      StorageObjectCleanupService storageObjectCleanupService,
      TempUploadReceiptRepository tempReceipts,
      StorageMaintenanceProperties properties) {
    return new StorageMaintenance(
        storageUploadService,
        storageBlobManager,
        storageObjectCleanupService,
        tempReceipts,
        properties);
  }
}
