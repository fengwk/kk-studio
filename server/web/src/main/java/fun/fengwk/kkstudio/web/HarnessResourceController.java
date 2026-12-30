package fun.fengwk.kkstudio.web;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.InvalidMediaTypeException;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.platform.account.StudioAccountService;
import fun.fengwk.kkstudio.platform.account.StudioBrowserSession;
import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.storage.ReadDeadline;
import fun.fengwk.kkstudio.platform.storage.dto.StoragePresignedUrlDTO;
import fun.fengwk.kkstudio.platform.storage.service.StorageBlobContentService;
import fun.fengwk.kkstudio.platform.storage.service.StorageBlobManager;
import fun.fengwk.kkstudio.platform.storage.service.StorageFileGrants;
import fun.fengwk.kkstudio.platform.storage.service.model.StorageBlob;
import fun.fengwk.kkstudio.platform.storage.service.model.StorageBlobState;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Objects;
import java.util.UUID;

/** Authenticated preview/download of a formal file link. */
@RestController
@RequestMapping("/api/harness/files")
public class HarnessResourceController {

  private static final Duration READ_TIMEOUT = Duration.ofMinutes(5);

  private final StorageFileGrants fileGrants;
  private final StorageBlobContentService contentService;
  private final StorageBlobManager blobManager;
  private final StudioAccountService accounts;

  public HarnessResourceController(
      StorageFileGrants fileGrants,
      StorageBlobContentService contentService,
      StorageBlobManager blobManager,
      StudioAccountService accounts) {
    this.fileGrants = Objects.requireNonNull(fileGrants, "fileGrants");
    this.contentService = Objects.requireNonNull(contentService, "contentService");
    this.blobManager = Objects.requireNonNull(blobManager, "blobManager");
    this.accounts = Objects.requireNonNull(accounts, "accounts");
  }

  @PostMapping("/download-url")
  public StoragePresignedUrlDTO downloadUrl(
      @RequestParam UUID fileToken, StudioPrincipal principal) {
    return blobManager.presignOriginalUrl(requireFileGrant(fileToken));
  }

  @PostMapping("/preview-url")
  public StoragePresignedUrlDTO previewUrl(
      @RequestParam UUID fileToken, StudioPrincipal principal) {
    return blobManager.presignPreviewUrl(requireFileGrant(fileToken));
  }

  @GetMapping
  public ResponseEntity<StreamingResponseBody> getResource(
      @RequestParam UUID fileToken,
      @RequestParam(defaultValue = "false") boolean download,
      StudioPrincipal principal,
      HttpServletRequest request) {
    StorageBlob blob = blobManager.getBlob(requireFileGrant(fileToken));
    if (blob == null || blob.getState() != StorageBlobState.ACTIVE) {
      throw DomainException.notFound("file");
    }
    String sessionToken = StudioBrowserSession.token(request);

    HttpHeaders headers = new HttpHeaders();
    headers.setContentType(contentType(blob.getMediaType()));
    headers.setContentDisposition(
        (download ? ContentDisposition.attachment() : ContentDisposition.inline())
            .filename("resource", StandardCharsets.UTF_8)
            .build());
    headers.setCacheControl("private, no-store");
    headers.set("X-Content-Type-Options", "nosniff");
    headers.set("Content-Security-Policy", "default-src 'none'; sandbox");

    StreamingResponseBody body =
        output -> {
          if (accounts
              .authenticate(sessionToken)
              .filter(current -> principal.userId().equals(current.userId()))
              .isEmpty()) {
            throw DomainException.unauthorized("NOT_AUTHENTICATED", "Login required");
          }
          Long blobId = requireFileGrant(fileToken);
          contentService.withBlobStream(
              blobId,
              ReadDeadline.after(READ_TIMEOUT),
              input -> {
                try {
                  input.transferTo(output);
                  return null;
                } catch (IOException error) {
                  throw new UncheckedIOException(error);
                }
              });
        };
    return new ResponseEntity<>(body, headers, HttpStatus.OK);
  }

  private Long requireFileGrant(UUID fileToken) {
    return fileGrants.resolve(fileToken).orElseThrow(() -> DomainException.notFound("file"));
  }

  private static MediaType contentType(String mediaType) {
    if (mediaType == null || mediaType.isBlank()) {
      return MediaType.APPLICATION_OCTET_STREAM;
    }
    try {
      return MediaType.parseMediaType(mediaType);
    } catch (InvalidMediaTypeException ignored) {
      return MediaType.APPLICATION_OCTET_STREAM;
    }
  }
}
