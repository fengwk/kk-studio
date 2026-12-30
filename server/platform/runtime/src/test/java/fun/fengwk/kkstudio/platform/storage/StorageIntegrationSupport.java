package fun.fengwk.kkstudio.platform.storage;

import static fun.fengwk.kkstudio.platform.storage.TestIds.nextId;

import org.springframework.jdbc.core.JdbcTemplate;

import fun.fengwk.kkstudio.platform.storage.dto.StorageUploadDTO;
import fun.fengwk.kkstudio.platform.storage.dto.StorageUploadReadyDTO;
import fun.fengwk.kkstudio.platform.storage.dto.StorageUploadReserveRequestDTO;
import fun.fengwk.kkstudio.platform.storage.service.StorageUploadService;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/** 存储集成测试共享基座：上传生命周期辅助方法（与 {@code StorageUploadServiceIntegrationTest} 同构）。 */
public class StorageIntegrationSupport {

  private final StorageUploadService storageUploadService;
  private final InMemoryS3StorageService s3Storage;
  private final JdbcTemplate jdbc;

  public StorageIntegrationSupport(
      StorageUploadService storageUploadService,
      InMemoryS3StorageService s3Storage,
      JdbcTemplate jdbc) {
    this.storageUploadService = storageUploadService;
    this.s3Storage = s3Storage;
    this.jdbc = jdbc;
  }

  public static Long createOwner(JdbcTemplate jdbc) {
    Long userId = nextId();
    jdbc.update(
        "insert into studio_user(id, username, password_hash, role) values (?, ?, 'x', 'USER')",
        userId,
        "owner-" + userId.toString().substring(0, 20));
    return userId;
  }

  public static Long ownerOf(JdbcTemplate jdbc, Long uploadId) {
    var owners =
        jdbc.query(
            "select owner_user_id from storage_upload where id = ?",
            (rs, row) -> rs.getObject(1, Long.class),
            uploadId);
    return owners.isEmpty() ? null : owners.getFirst();
  }

  public StorageUploadService storageUploadService() {
    return storageUploadService;
  }

  public StorageUploadDTO reserve(String filename, String mediaType, long size, String sha256) {
    StorageUploadReserveRequestDTO request = new StorageUploadReserveRequestDTO();
    request.setFilename(filename);
    request.setMediaType(mediaType);
    request.setSizeBytes(size);
    request.setSha256(sha256);
    if (mediaType.startsWith("image/")) {
      request.setOriginalWidth(16);
      request.setOriginalHeight(12);
      request.setStoredWidth(16);
      request.setStoredHeight(12);
    }
    return storageUploadService.reserve(request, createOwner(jdbc));
  }

  public void putUploadContent(String uploadId, byte[] content, String contentType) {
    s3Storage.putDirect(
        StorageObjectKeys.uploadOriginal(Long.valueOf(uploadId)), content, contentType);
  }

  /** 完成一次新上传并返回 blob id（blob ref_count = 1，upload 行持有该引用）。 */
  public String completeFirstUpload(byte[] content) {
    StorageUploadDTO pending =
        reserve("first.bin", "application/octet-stream", content.length, sha256Hex(content));
    putUploadContent(pending.getId(), content, "application/octet-stream");
    return ((StorageUploadReadyDTO)
            storageUploadService.complete(
                Long.valueOf(pending.getId()),
                StorageIntegrationSupport.ownerOf(jdbc, Long.valueOf(pending.getId()))))
        .getBlobId();
  }

  /** 把上传创建时间回拨到默认 TTL（86400s）之外，使其在当下 policy 下已过期。 */
  public void backdateUpload(String uploadId) {
    jdbc.update(
        "update storage_upload set created_at = current_timestamp - interval '2 days' where id = ?",
        Long.valueOf(uploadId));
  }

  public long blobRefCount(String blobId) {
    return jdbc.queryForObject(
        "select ref_count from storage_blob where id = ?", Long.class, Long.valueOf(blobId));
  }

  public int blobRowCount() {
    return jdbc.queryForObject("select count(*) from storage_blob", Integer.class);
  }

  public String sha256Hex(byte[] bytes) {
    try {
      return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    } catch (NoSuchAlgorithmException error) {
      throw new AssertionError(error);
    }
  }

  public static byte[] utf8(String text) {
    return text.getBytes(StandardCharsets.UTF_8);
  }
}
