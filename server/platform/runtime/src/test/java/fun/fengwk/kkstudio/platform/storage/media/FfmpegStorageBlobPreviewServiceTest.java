package fun.fengwk.kkstudio.platform.storage.media;

import static fun.fengwk.kkstudio.platform.storage.TestIds.nextId;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockConstruction;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import software.amazon.awssdk.core.exception.ApiCallTimeoutException;

import fun.fengwk.kkstudio.platform.settings.SystemSettings;
import fun.fengwk.kkstudio.platform.settings.SystemSettingsSnapshot;
import fun.fengwk.kkstudio.platform.settings.SystemSettingsTestFixture;
import fun.fengwk.kkstudio.platform.storage.InMemoryS3StorageService;
import fun.fengwk.kkstudio.platform.storage.ReadDeadline;
import fun.fengwk.kkstudio.platform.storage.StorageObjectKeys;
import fun.fengwk.kkstudio.platform.storage.s3.S3StorageService;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

/** {@link FfmpegStorageBlobPreviewService} 硬截止与配置校验测试。 */
class FfmpegStorageBlobPreviewServiceTest {

  @TempDir Path tempDir;

  @Test
  void eachRenderUsesOneSettingsGeneration() {
    StorageMediaProperties properties = new StorageMediaProperties();
    properties.setTempDir(tempDir);
    InMemoryS3StorageService s3 = new InMemoryS3StorageService();
    SystemSettingsSnapshot snapshot = mock(SystemSettingsSnapshot.class);
    var first = settings(2000L, 320, 65);
    var second = settings(4000L, 640, 95);
    when(snapshot.get()).thenReturn(first, second);
    var generations = List.of(first.storageMedia(), second.storageMedia()).iterator();
    try (var runners =
        mockConstruction(
            MediaProcessRunner.class,
            (runner, context) -> {
              doAnswer(
                      call -> {
                        List<String> command = call.getArgument(0);
                        var expected = generations.next();
                        int dimension = expected.thumbnailMaxDimension();
                        assertEquals(
                            "scale="
                                + dimension
                                + ":"
                                + dimension
                                + ":force_original_aspect_ratio=decrease",
                            command.get(command.indexOf("-vf") + 1));
                        assertEquals(
                            Integer.toString(expected.thumbnailQuality()),
                            command.get(command.indexOf("-quality") + 1));
                        assertEquals(
                            Duration.ofMillis(expected.mediaProcessTimeoutMillis()),
                            call.getArgument(3, Duration.class));
                        Files.write(Path.of(command.getLast()), new byte[] {1});
                        return null;
                      })
                  .when(runner)
                  .run(any(), any(), any(), any());
            })) {
      var service = new FfmpegStorageBlobPreviewService(properties, snapshot, s3);
      for (int size : List.of(1, 2)) {
        Long id = nextId();
        s3.putDirect(StorageObjectKeys.blobOriginal(id), new byte[size], "image/png");
        assertTrue(
            service.ensurePreview(id, "image/png", ReadDeadline.after(Duration.ofSeconds(10))));
        assertTrue(s3.hasObject(StorageObjectKeys.blobPreview(id)));
      }
      verify(runners.constructed().getFirst(), times(2)).run(any(), any(), any(), any());
    }
  }

  private static SystemSettings settings(long timeout, int size, int quality) {
    SystemSettings settings = mock(SystemSettings.class);
    when(settings.storageMedia())
        .thenReturn(
            new SystemSettings.StorageMedia(
                86400L,
                1800L,
                3600L,
                timeout,
                size,
                quality,
                SystemSettingsTestFixture.STORAGE_MEDIA.imageTier(),
                20));
    return settings;
  }

  /** 测试意图：硬截止已过期时不得发起 S3 存在性检查或预览 PUT，直接超时中止。 */
  @Test
  void expiredDeadlineAbortsBeforeAnyS3Write() throws InterruptedException {
    StorageMediaProperties properties = new StorageMediaProperties();
    properties.setTempDir(tempDir);
    InMemoryS3StorageService s3 = new InMemoryS3StorageService();
    Long blobId = nextId();
    s3.putDirect(StorageObjectKeys.blobOriginal(blobId), new byte[] {1, 2, 3}, "image/png");
    s3.clearNetworkCalls();
    FfmpegStorageBlobPreviewService service =
        new FfmpegStorageBlobPreviewService(
            properties, SystemSettingsTestFixture.snapshot(SystemSettingsTestFixture.DEFAULT), s3);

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
            properties, SystemSettingsTestFixture.snapshot(SystemSettingsTestFixture.DEFAULT), s3);

    assertFalse(
        service.ensurePreview(
            nextId(), "application/pdf", ReadDeadline.after(Duration.ofSeconds(5))));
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
                SystemSettingsTestFixture.snapshot(SystemSettingsTestFixture.DEFAULT),
                mock(S3StorageService.class)));
  }
}
