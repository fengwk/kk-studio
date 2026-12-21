package fun.fengwk.kkstudio.platform.orchestration;

import fun.fengwk.kkstudio.platform.orchestration.TempUploadReceipt.Reference;
import fun.fengwk.kkstudio.platform.storage.service.StorageUploadService.StagedUpload;

import java.util.UUID;

/** Stages a host original against an authorized Temp receipt, outside the archive transaction. */
@FunctionalInterface
public interface TempArchiveStager {
  StagedUpload stage(UUID actor, UUID spaceId, UUID receiptId, Reference source);
}
