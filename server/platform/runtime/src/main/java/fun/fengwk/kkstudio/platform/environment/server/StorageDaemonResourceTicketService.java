package fun.fengwk.kkstudio.platform.environment.server;

import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import fun.fengwk.kkstudio.common.error.DomainErrorCode;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.number.DecimalLongs;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.platform.daemon.DaemonPresignedPut;
import fun.fengwk.kkstudio.platform.daemon.server.DaemonResourceTicketService;
import fun.fengwk.kkstudio.platform.storage.dto.StoragePresignedUrlDTO;
import fun.fengwk.kkstudio.platform.storage.dto.StorageUploadDTO;
import fun.fengwk.kkstudio.platform.storage.dto.StorageUploadPendingDTO;
import fun.fengwk.kkstudio.platform.storage.dto.StorageUploadReadyDTO;
import fun.fengwk.kkstudio.platform.storage.dto.StorageUploadReserveRequestDTO;
import fun.fengwk.kkstudio.platform.storage.service.StorageUploadService;

import java.util.Map;
import java.util.Objects;

/**
 * {@link DaemonResourceTicketService} 的 Platform 实现：把 Daemon 的调用作用域上传映射到全局 Blob 上传契约。
 *
 * <p>语义完全由 {@link StorageUploadService} 决定：{@code reserve} 始终返回 PENDING 与携带 {@code
 * x-amz-checksum-sha256} 与 {@code If-None-Match: *} 的预签名 PUT；{@code renew} 为未完成上传重签 PUT，对已完成上传返回
 * READY；{@code commit} 校验直传对象的真实大小与校验和后绑定 blob 并返回 READY；{@code release} 只请求全局清理。
 *
 * <p><b>不泄漏物理事实：</b>bucket 与对象物理 key 从不进入票据；失败只回执有界、无敏感信息的说明（上传行 id 与状态足够让 Daemon 决策）。
 */
@Slf4j
@Service
public class StorageDaemonResourceTicketService implements DaemonResourceTicketService {

  /** 缺省文件名前缀：Daemon 未声明展示名时给出稳定、非空且不泄漏物理 key 的展示名。 */
  private static final String FALLBACK_NAME_PREFIX = "resource-";

  private final StorageUploadService uploadService;

  public StorageDaemonResourceTicketService(StorageUploadService uploadService) {
    this.uploadService = Objects.requireNonNull(uploadService, "uploadService");
  }

  @Override
  public Ticket reserve(EnvironmentId environmentId, String invocationId, TransferRequest request) {
    Objects.requireNonNull(environmentId, "environmentId");
    Objects.requireNonNull(invocationId, "invocationId");
    Objects.requireNonNull(request, "request");
    StorageUploadReserveRequestDTO reserve = new StorageUploadReserveRequestDTO();
    reserve.setFilename(filenameOf(request));
    reserve.setMediaType(request.mediaType());
    reserve.setSizeBytes(request.size());
    reserve.setSha256(request.sha256());
    try {
      return toPendingTicket(uploadService.reserveStaged(reserve));
    } catch (RuntimeException error) {
      log.warn(
          "daemon resource ticket reserve failed errorType={}", error.getClass().getSimpleName());
      return failed();
    }
  }

  @Override
  public Ticket renew(EnvironmentId environmentId, String invocationId, Long uploadId) {
    Objects.requireNonNull(environmentId, "environmentId");
    Objects.requireNonNull(invocationId, "invocationId");
    Objects.requireNonNull(uploadId, "uploadId");
    try {
      return toTicket(uploadService.renewStaged(uploadId));
    } catch (RuntimeException error) {
      logFailure("renew", uploadId, error);
      return failed();
    }
  }

  @Override
  public Ticket commit(EnvironmentId environmentId, String invocationId, Long uploadId) {
    Objects.requireNonNull(environmentId, "environmentId");
    Objects.requireNonNull(invocationId, "invocationId");
    Objects.requireNonNull(uploadId, "uploadId");
    try {
      Ticket.Ready ready = toReadyTicket(uploadService.complete(uploadId));
      if (!uploadId.equals(ready.uploadId())) {
        throw new IllegalStateException("complete must return READY for the requested upload");
      }
      return ready;
    } catch (RuntimeException error) {
      if (error instanceof DomainException domain
          && domain.code() == DomainErrorCode.CONFLICT
          && "STORAGE_VERIFICATION".equals(domain.reason())) {
        // 对象尚未就绪是可重试事实，不回显服务端细节，也不写警告。
        return new Ticket.Failed("uploaded object is not ready yet");
      }
      logFailure("commit", uploadId, error);
      return failed();
    }
  }

  @Override
  public void release(EnvironmentId environmentId, String invocationId, Long uploadId) {
    Objects.requireNonNull(environmentId, "environmentId");
    Objects.requireNonNull(invocationId, "invocationId");
    if (uploadId == null) {
      return;
    }
    try {
      uploadService.delete(uploadId);
    } catch (DomainException error) {
      if (error.code() != DomainErrorCode.NOT_FOUND || !"upload".equals(error.resource())) {
        throw error;
      }
      // 已被消费或已被后台回收：释放本就幂等。
    } catch (RuntimeException error) {
      logFailure("release", uploadId, error);
    }
  }

  /** 只记异常类型：异常消息可能含预签名地址。 */
  private static void logFailure(String operation, Long id, RuntimeException error) {
    log.warn(
        "daemon resource ticket {} failed id={} errorType={}",
        operation,
        id,
        error.getClass().getSimpleName());
  }

  /** 稳定且非空的展示名：Daemon 声明优先，否则按传输 id 派生。 */
  private static String filenameOf(TransferRequest request) {
    if (request.name() != null && !request.name().isBlank()) {
      return request.name();
    }
    return FALLBACK_NAME_PREFIX + request.transferId();
  }

  private static Ticket toTicket(StorageUploadDTO dto) {
    Objects.requireNonNull(dto, "storage upload");
    return switch (dto) {
      case StorageUploadReadyDTO ready -> toReadyTicket(ready);
      case StorageUploadPendingDTO pending -> toPendingTicket(pending);
    };
  }

  private static Ticket.Pending toPendingTicket(StorageUploadPendingDTO pending) {
    Objects.requireNonNull(pending, "storage upload");
    Long uploadId = parseUploadId(pending.getId());
    StoragePresignedUrlDTO presigned = pending.getPresignedPut();
    if (presigned == null
        || presigned.getMethod() == null
        || presigned.getUrl() == null
        || presigned.getExpiresAt() == null) {
      throw new IllegalStateException("PENDING upload must carry a presigned PUT");
    }
    Map<String, String> headers =
        presigned.getHeaders() == null ? Map.of() : Map.copyOf(presigned.getHeaders());
    return new Ticket.Pending(
        uploadId,
        new DaemonPresignedPut(
            presigned.getMethod().name(),
            presigned.getUrl(),
            headers,
            presigned.getExpiresAt().toEpochMilli()));
  }

  private static Ticket.Ready toReadyTicket(StorageUploadReadyDTO ready) {
    Objects.requireNonNull(ready, "storage upload");
    Long uploadId = parseUploadId(ready.getId());
    parseId(ready.getBlobId(), "blobId");
    return new Ticket.Ready(uploadId);
  }

  private static Long parseUploadId(String id) {
    return parseId(id, "uploadId");
  }

  private static Long parseId(String value, String field) {
    Objects.requireNonNull(value, field);
    try {
      return DecimalLongs.parsePositive(value, field);
    } catch (IllegalArgumentException error) {
      throw new IllegalStateException(field + " must be a canonical positive decimal ID", error);
    }
  }

  private static Ticket failed() {
    // 只报告有界、无敏感信息的失败说明：单次传输失败不应把存储细节暴露给 Daemon。
    return new Ticket.Failed("resource upload is unavailable");
  }
}
