package fun.fengwk.kkstudio.platform.orchestration;

import org.springframework.stereotype.Service;
import software.amazon.awssdk.services.s3.model.NoSuchKeyException;

import fun.fengwk.kkstudio.common.error.DomainErrorCode;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.platform.harness.access.ExecutionLookup.Execution;
import fun.fengwk.kkstudio.platform.storage.ReadDeadline;
import fun.fengwk.kkstudio.platform.storage.error.StorageReadInterruptedException;
import fun.fengwk.kkstudio.platform.storage.error.StorageReadTimeoutException;
import fun.fengwk.kkstudio.platform.storage.service.StorageBlobContentService;
import fun.fengwk.kkstudio.platform.storage.service.StorageBlobManager;
import fun.fengwk.kkstudio.platform.storage.service.StorageFileGrants;
import fun.fengwk.kkstudio.platform.storage.service.model.StorageBlobState;
import fun.fengwk.kkstudio.platform.temp.ExecutionTempPublisher;

import java.io.FilterInputStream;
import java.io.IOException;
import java.time.Duration;
import java.util.UUID;
import java.util.function.BooleanSupplier;

/** Streams a granted file into the authorized execution's managed Temp. */
@Service
final class ResourceDownloadService {
  sealed interface Result {}

  enum Rejection implements Result {
    DENIED,
    UNAVAILABLE
  }

  record Download(String path, String mediaType, long sizeBytes) implements Result {}

  private final StorageFileGrants grants;
  private final StorageBlobManager blobs;
  private final StorageBlobContentService contents;
  private final ExecutionTempPublisher temp;

  ResourceDownloadService(
      StorageFileGrants grants,
      StorageBlobManager blobs,
      StorageBlobContentService contents,
      ExecutionTempPublisher temp) {
    this.grants = grants;
    this.blobs = blobs;
    this.contents = contents;
    this.temp = temp;
  }

  Result download(Execution execution, UUID token, BooleanSupplier authorized) {
    Long id = grants.resolve(token).orElse(null);
    if (id == null) {
      return Rejection.DENIED;
    }
    var blob = blobs.getBlob(id);
    if (blob == null || blob.getState() != StorageBlobState.ACTIVE) {
      return Rejection.DENIED;
    }
    long size = blob.getSizeBytes();
    if (size < 0 || size > (2L << 30)) {
      return Rejection.UNAVAILABLE;
    }
    String type = blob.getMediaType();
    String media = type == null || type.isBlank() ? "application/octet-stream" : type;
    BooleanSupplier valid =
        () ->
            !Thread.currentThread().isInterrupted()
                && authorized.getAsBoolean()
                && grants.resolve(token).filter(id::equals).isPresent();
    try {
      return contents.withBlobStream(
          id,
          ReadDeadline.after(Duration.ofMinutes(3)),
          stream -> {
            if (!valid.getAsBoolean()) {
              return Rejection.DENIED;
            }
            // ManagedTempPublisher probes EOF with read() before closing the upload for
            // publication.
            var checked =
                new FilterInputStream(stream) {
                  @Override
                  public int read() throws IOException {
                    int value = super.read();
                    if (value == -1 && !valid.getAsBoolean()) {
                      throw DomainException.forbidden("RESOURCE_DENIED", "File unavailable");
                    }
                    return value;
                  }
                };
            var result =
                temp.publish(
                    execution.tempTarget(),
                    filename(media),
                    checked,
                    size,
                    blob.getSha256(),
                    media);
            return new Download(result.path(), media, size);
          });
    } catch (NoSuchKeyException missing) {
      return Rejection.DENIED;
    } catch (StorageReadInterruptedException interrupted) {
      Thread.currentThread().interrupt();
      return Rejection.UNAVAILABLE;
    } catch (StorageReadTimeoutException timeout) {
      return Rejection.UNAVAILABLE;
    } catch (DomainException failure) {
      return failure.code() == DomainErrorCode.NOT_FOUND
              || failure.code() == DomainErrorCode.FORBIDDEN
          ? Rejection.DENIED
          : Rejection.UNAVAILABLE;
    }
  }

  private static String filename(String media) {
    return "resource."
        + switch (media) {
          case "application/pdf" -> "pdf";
          case "text/plain" -> "txt";
          case "text/markdown" -> "md";
          case "application/json" -> "json";
          case "image/png" -> "png";
          case "image/jpeg" -> "jpg";
          case "image/webp" -> "webp";
          case "image/gif" -> "gif";
          case "audio/mpeg" -> "mp3";
          case "video/mp4" -> "mp4";
          default -> "bin";
        };
  }
}
