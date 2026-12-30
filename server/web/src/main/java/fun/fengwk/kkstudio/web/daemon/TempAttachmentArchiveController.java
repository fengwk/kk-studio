package fun.fengwk.kkstudio.web.daemon;

import lombok.RequiredArgsConstructor;
import org.jspecify.annotations.Nullable;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.orchestration.TempAttachmentArchiveService;
import fun.fengwk.kkstudio.platform.storage.ReadDeadline;
import fun.fengwk.kkstudio.platform.storage.service.StorageBlobContentService;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Duration;

@RestController
@RequiredArgsConstructor
class TempAttachmentArchiveController {
  private static final String ARCHIVE =
      "/api/chat-spaces/{spaceId}/sessions/{sessionId}/temp-attachments/{receiptId}/archive";
  private final TempAttachmentArchiveService archives;
  private final StorageBlobContentService blobs;

  public record ArchiveStatus(@Nullable Long blobId) {}

  @GetMapping(ARCHIVE)
  public ArchiveStatus status(
      @PathVariable Long spaceId,
      @PathVariable Long sessionId,
      @PathVariable Long receiptId,
      StudioPrincipal principal) {
    return new ArchiveStatus(archives.find(principal.userId(), spaceId, sessionId, receiptId));
  }

  @PostMapping(ARCHIVE)
  public ArchiveStatus archive(
      @PathVariable Long spaceId,
      @PathVariable Long sessionId,
      @PathVariable Long receiptId,
      StudioPrincipal principal) {
    return new ArchiveStatus(archives.archive(principal.userId(), spaceId, sessionId, receiptId));
  }

  @GetMapping("/api/chat-spaces/{spaceId}/sessions/{sessionId}/blobs/{blobId}/download")
  public ResponseEntity<StreamingResponseBody> download(
      @PathVariable Long spaceId,
      @PathVariable Long sessionId,
      @PathVariable Long blobId,
      StudioPrincipal principal) {
    Long actor = principal.userId();
    archives.requireDownload(actor, spaceId, sessionId, blobId);
    StreamingResponseBody body =
        output -> {
          archives.requireDownload(actor, spaceId, sessionId, blobId);
          blobs.withBlobStream(
              blobId,
              ReadDeadline.after(Duration.ofMinutes(5)),
              input -> {
                try {
                  input.transferTo(output);
                  return null;
                } catch (IOException ex) {
                  throw new UncheckedIOException(ex);
                }
              });
        };
    return ResponseEntity.ok()
        .contentType(MediaType.APPLICATION_OCTET_STREAM)
        .header(HttpHeaders.CONTENT_DISPOSITION, "attachment")
        .header(HttpHeaders.CACHE_CONTROL, "private, no-store")
        .header("X-Content-Type-Options", "nosniff")
        .body(body);
  }
}
