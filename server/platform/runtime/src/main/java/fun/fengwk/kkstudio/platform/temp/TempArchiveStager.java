package fun.fengwk.kkstudio.platform.temp;

import fun.fengwk.kkstudio.platform.storage.service.StorageUploadService.StagedUpload;
import fun.fengwk.kkstudio.platform.temp.TempUploadReceipt.Reference;

/** Stages a host original against an authorized Temp receipt, outside the archive transaction. */
@FunctionalInterface
public interface TempArchiveStager {
  StagedUpload stage(Long actor, Long spaceId, Long receiptId, Reference source);
}
