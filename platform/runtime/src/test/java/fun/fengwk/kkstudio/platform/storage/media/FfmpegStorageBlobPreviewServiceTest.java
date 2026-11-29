package fun.fengwk.kkstudio.platform.storage.media;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import software.amazon.awssdk.core.exception.ApiCallTimeoutException;

import fun.fengwk.kkstudio.platform.settings.SystemSettingsSnapshot;
import fun.fengwk.kkstudio.platform.settings.SystemSettingsTestFixture;
import fun.fengwk.kkstudio.platform.storage.InMemoryS3StorageService;
import fun.fengwk.kkstudio.platform.storage.ReadDeadline;
import fun.fengwk.kkstudio.platform.storage.StorageObjectKeys;
import fun.fengwk.kkstudio.platform.storage.s3.S3StorageService;

import java.nio.file.Path;
import java.time.Duration;
import java.util.UUID;

/** {@link FfmpegStorageBlobPreviewService} 硬截止与配置校验测试。 */
class FfmpegStorageBlobPreviewServiceTest {

  @TempDir Path tempDir;

  /** 测试意图：硬截止已过期时不得发起 S3 存在性检查或预览 PUT，直接超时中止。 */
  @Test
  void expiredDeadlineAbortsBeforeAnyS3Write() throws InterruptedException {
    StorageMediaProperties properties = new StorageMediaProperties();
    properties.setTempDir(tempDir);
    InMemoryS3StorageService s3 = new InMemoryS3StorageService();
    UUID blobId = UUID.randomUUID();
    s3.putDirect(StorageObjectKeys.blobOriginal(blobId), new byte[] {1, 2, 3}, "image/png");
    s3.clearNetworkCalls();
    FfmpegStorageBlobPreviewService service =
        new FfmpegStorageBlobPreviewService(
            properties, new SystemSettingsSnapshot(SystemSettingsTestFixture.DEFAULT), s3);

    ReadDeadline expired = ReadDeadline.after(Duration.ofMillis(1));
    Thread.sleep(15L);

    assertThrows(
        ApiCallTimeoutException.class, () -> service.ensurePreview(blobId, "image/png", expired));
    assertFalse(s3.hasObject(StorageObjectKeys.blobPreview(blobId)));
    assertFalse(
        s3.networkCalls().stream().anyMatch(call -> "putObject".equals(call.operation())),
        "expired preview must never issue a PUT");
  }

  /** 测试意图：非图片/视频媒体类型直接跳过，不访问 S3。 */
  @Test
  void nonPreviewableMediaTypeSkipsWithoutS3() {
    StorageMediaProperties properties = new StorageMediaProperties();
    properties.setTempDir(tempDir);
    S3StorageService s3 = mock(S3StorageService.class);
    FfmpegStorageBlobPreviewService service =
        new FfmpegStorageBlobPreviewService(
            properties, new SystemSettingsSnapshot(SystemSettingsTestFixture.DEFAULT), s3);

    assertFalse(
        service.ensurePreview(
            UUID.randomUUID(), "application/pdf", ReadDeadline.after(Duration.ofSeconds(5))));
    verify(s3, never()).exists(anyString(), any());
    verify(s3, never()).putObject(anyString(), any(), anyLong(), anyString(), any(), any());
  }

  /** 测试意图：非法部署硬截止配置在构造期即拒绝。 */
  @Test
  void rejectsNonPositiveOperationTimeout() {
    StorageMediaProperties zero = new StorageMediaProperties();
    zero.setOperationTimeout(Duration.ZERO);
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new FfmpegStorageBlobPreviewService(
                zero,
                new SystemSettingsSnapshot(SystemSettingsTestFixture.DEFAULT),
                mock(S3StorageService.class)));
  }
}
