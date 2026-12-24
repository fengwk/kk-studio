package fun.fengwk.kkstudio.platform.temp;

import fun.fengwk.kkstudio.platform.storage.service.StorageUploadService.StagedUpload;
import fun.fengwk.kkstudio.platform.temp.TempUploadReceipt.Reference;

import java.util.UUID;

/** Stages a host original against an authorized Temp receipt, outside the archive transaction. */
@FunctionalInterface
public interface TempArchiveStager {
  StagedUpload stage(UUID actor, UUID spaceId, UUID receiptId, Reference source);
}
