package fun.fengwk.kkstudio.platform.orchestration;

import org.springframework.stereotype.Component;
import software.amazon.awssdk.services.s3.model.NoSuchKeyException;
import tools.jackson.databind.ObjectMapper;

import fun.fengwk.kkstudio.common.error.DomainErrorCode;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.resource.ResourceRef;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionResult;
import fun.fengwk.kkstudio.platform.daemon.protocol.PluginTransfer;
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
import java.util.List;
import java.util.function.BooleanSupplier;

@Component
final class ExecutionResourceDownload implements ExecutionOperations.Operation {
  private final StorageFileGrants grants;
  private final StorageBlobManager blobs;
  private final StorageBlobContentService contents;
  private final ExecutionTempPublisher temp;
  private final ObjectMapper json;

  ExecutionResourceDownload(
      StorageFileGrants grants,
      StorageBlobManager blobs,
      StorageBlobContentService contents,
      ExecutionTempPublisher temp,
      ObjectMapper json) {
    this.grants = grants;
    this.blobs = blobs;
    this.contents = contents;
    this.temp = temp;
    this.json = json;
  }

  @Override
  public String name() {
    return "resource.download";
  }

  @Override
  public ExecutionResult execute(Execution execution, List<String> args) {
    return ExecutionOperations.forbidden();
  }

  @Override
  public ExecutionResult execute(
      Execution execution,
      List<String> args,
      String operationId,
      Long executionId,
      PluginTransfer transfer,
      BooleanSupplier authorized) {
    var token = args.size() == 1 ? ResourceRef.fileToken(args.getFirst()) : null;
    if (transfer != null
        || token == null
        || !ResourceRef.sessionResourceUri(token).equals(args.getFirst())) {
      return ExecutionOperations.invalid();
    }
    Long id = grants.resolve(token).orElse(null);
    if (id == null) {
      return ExecutionOperations.forbidden();
    }
    var blob = blobs.getBlob(id);
    if (blob == null || blob.getState() != StorageBlobState.ACTIVE) {
      return ExecutionOperations.forbidden();
    }
    long size = blob.getSizeBytes();
    if (size < 0 || size > (2L << 30)) {
      return ExecutionOperations.unavailable();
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
              return ExecutionOperations.forbidden();
            }
            // The publisher checks EOF before closing the upload for atomic publication.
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
            // The bounded byte count is a JSON number, not a string-encoded Long identity.
            return ExecutionOperations.success(
                json,
                json.createObjectNode()
                    .put("path", result.path())
                    .put("mediaType", media)
                    .put("sizeBytes", size));
          });
    } catch (NoSuchKeyException missing) {
      return ExecutionOperations.forbidden();
    } catch (StorageReadInterruptedException interrupted) {
      Thread.currentThread().interrupt();
      return ExecutionOperations.unavailable();
    } catch (StorageReadTimeoutException timeout) {
      return ExecutionOperations.unavailable();
    } catch (DomainException failure) {
      return failure.code() == DomainErrorCode.NOT_FOUND
              || failure.code() == DomainErrorCode.FORBIDDEN
          ? ExecutionOperations.forbidden()
          : ExecutionOperations.unavailable();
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
