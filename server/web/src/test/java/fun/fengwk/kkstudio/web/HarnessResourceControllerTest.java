package fun.fengwk.kkstudio.web;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.mockito.Mockito;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.platform.account.StudioAccountService;
import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.account.role.StudioRole;
import fun.fengwk.kkstudio.platform.storage.ReadDeadline;
import fun.fengwk.kkstudio.platform.storage.dto.StoragePresignedUrlDTO;
import fun.fengwk.kkstudio.platform.storage.service.StorageBlobContentService;
import fun.fengwk.kkstudio.platform.storage.service.StorageBlobManager;
import fun.fengwk.kkstudio.platform.storage.service.StorageFileGrants;
import fun.fengwk.kkstudio.platform.storage.service.model.StorageBlob;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;

/** Streams only ACTIVE content for a valid file token. */
class HarnessResourceControllerTest {

  private static final UUID TOKEN = UUID.randomUUID();
  private static final Long RESOURCE_ID = 9007199254741203L;
  private static final StudioPrincipal PRINCIPAL = new StudioPrincipal(1L, StudioRole.USER);

  private final StorageFileGrants grants = Mockito.mock(StorageFileGrants.class);
  private final StudioAccountService accounts = Mockito.mock(StudioAccountService.class);
  private final MockHttpServletRequest request = new MockHttpServletRequest();
  private final StorageBlobManager blobManager = Mockito.mock(StorageBlobManager.class);
  private final StorageBlobContentService contentService =
      Mockito.mock(StorageBlobContentService.class);
  private final HarnessResourceController controller =
      new HarnessResourceController(grants, contentService, blobManager, accounts);

  @BeforeEach
  void setUp() {
    request.setCookies(new Cookie("studio_session", "session"));
    when(accounts.authenticate("session")).thenReturn(Optional.of(PRINCIPAL));
    when(grants.resolve(TOKEN)).thenReturn(Optional.of(RESOURCE_ID));
    when(blobManager.getBlob(RESOURCE_ID)).thenReturn(activeBlob());
  }

  @Test
  void signsOnlyFilesWithValidGrants() {
    StoragePresignedUrlDTO original = Mockito.mock(StoragePresignedUrlDTO.class);
    StoragePresignedUrlDTO preview = Mockito.mock(StoragePresignedUrlDTO.class);
    when(blobManager.presignOriginalUrl(RESOURCE_ID)).thenReturn(original);
    when(blobManager.presignPreviewUrl(RESOURCE_ID)).thenReturn(preview);

    assertEquals(original, controller.downloadUrl(TOKEN, PRINCIPAL));
    assertEquals(preview, controller.previewUrl(TOKEN, PRINCIPAL));
    verify(grants, Mockito.times(2)).resolve(TOKEN);
  }

  @Test
  void rejectsUnheldBlobBeforeSigning() {
    when(grants.resolve(TOKEN)).thenReturn(Optional.empty());
    assertThrows(DomainException.class, () -> controller.downloadUrl(TOKEN, PRINCIPAL));
    verify(grants).resolve(TOKEN);
    verify(blobManager, never()).presignOriginalUrl(any());
  }

  @Test
  void rejectsInactiveBlobBeforeSigningOrStreaming() {
    StorageBlob inactive = activeBlob();
    inactive.setRefCount(0);
    when(blobManager.getBlob(RESOURCE_ID)).thenReturn(inactive);
    when(grants.resolve(TOKEN)).thenReturn(Optional.empty(), Optional.of(RESOURCE_ID));

    assertThrows(DomainException.class, () -> controller.downloadUrl(TOKEN, PRINCIPAL));
    assertThrows(
        DomainException.class, () -> controller.getResource(TOKEN, false, PRINCIPAL, request));

    verify(blobManager, never()).presignOriginalUrl(any());
    verify(contentService, never()).withBlobStream(eq(RESOURCE_ID), any(ReadDeadline.class), any());
  }

  @Test
  void rejectsUnknownTokenBeforeLoadingBlob() {
    when(grants.resolve(TOKEN)).thenReturn(Optional.empty());

    assertThrows(
        DomainException.class, () -> controller.getResource(TOKEN, false, PRINCIPAL, request));

    verify(grants).resolve(TOKEN);
    verifyNoInteractions(blobManager, contentService);
  }

  @Test
  void streamsActiveSessionResourceWithInlineSecurityHeaders() throws Exception {
    when(blobManager.getBlob(RESOURCE_ID)).thenReturn(activeBlob());
    doAnswer(
            invocation -> {
              Function<InputStream, Object> consumer = invocation.getArgument(2);
              return consumer.apply(
                  new ByteArrayInputStream("resource bytes".getBytes(StandardCharsets.UTF_8)));
            })
        .when(contentService)
        .withBlobStream(eq(RESOURCE_ID), any(ReadDeadline.class), any());

    ResponseEntity<StreamingResponseBody> response =
        controller.getResource(TOKEN, false, PRINCIPAL, request);
    ByteArrayOutputStream output = new ByteArrayOutputStream();
    response.getBody().writeTo(output);

    assertEquals(HttpStatus.OK, response.getStatusCode());
    assertEquals(MediaType.TEXT_PLAIN, response.getHeaders().getContentType());
    assertEquals(
        ContentDisposition.inline().filename("resource", StandardCharsets.UTF_8).build(),
        response.getHeaders().getContentDisposition());
    assertEquals("private, no-store", response.getHeaders().getCacheControl());
    assertEquals("nosniff", response.getHeaders().getFirst("X-Content-Type-Options"));
    assertEquals(
        "default-src 'none'; sandbox", response.getHeaders().getFirst("Content-Security-Policy"));
    assertEquals("resource bytes", output.toString(StandardCharsets.UTF_8));

    InOrder order = inOrder(grants, accounts, blobManager);
    order.verify(grants).resolve(TOKEN);
    order.verify(blobManager).getBlob(RESOURCE_ID);
    order.verify(accounts).authenticate("session");
    order.verify(grants).resolve(TOKEN);
    verify(contentService).withBlobStream(eq(RESOURCE_ID), any(ReadDeadline.class), any());
  }

  @Test
  void fallsBackToBinaryMediaTypeWhenBlobMediaTypeIsMissingOrInvalid() {
    StorageBlob blob = activeBlob();
    when(blobManager.getBlob(RESOURCE_ID)).thenReturn(blob);

    for (String mediaType : new String[] {null, "", "not a media type"}) {
      blob.setMediaType(mediaType);
      ResponseEntity<StreamingResponseBody> response =
          controller.getResource(TOKEN, false, PRINCIPAL, request);
      assertEquals(MediaType.APPLICATION_OCTET_STREAM, response.getHeaders().getContentType());
    }
  }

  @Test
  void downloadsAsAttachmentAndRejectsNonActiveBlobs() {
    StorageBlob deletingBlob = activeBlob();
    deletingBlob.setRefCount(0);
    when(blobManager.getBlob(RESOURCE_ID)).thenReturn(deletingBlob);

    assertThrows(
        DomainException.class, () -> controller.getResource(TOKEN, true, PRINCIPAL, request));
    verify(contentService, never()).withBlobStream(eq(RESOURCE_ID), any(ReadDeadline.class), any());

    deletingBlob.setRefCount(1);
    ResponseEntity<StreamingResponseBody> response =
        controller.getResource(TOKEN, true, PRINCIPAL, request);

    assertEquals(
        ContentDisposition.attachment().filename("resource", StandardCharsets.UTF_8).build(),
        response.getHeaders().getContentDisposition());
  }

  @Test
  void rechecksAccountAndGrantBeforeStreaming() {
    var response = controller.getResource(TOKEN, false, PRINCIPAL, request);
    when(accounts.authenticate("session"))
        .thenReturn(Optional.of(new StudioPrincipal(2L, StudioRole.USER)));
    assertThrows(
        DomainException.class, () -> response.getBody().writeTo(new ByteArrayOutputStream()));
    when(accounts.authenticate("session")).thenReturn(Optional.of(PRINCIPAL));
    when(grants.resolve(TOKEN)).thenReturn(Optional.empty());
    assertThrows(
        DomainException.class, () -> response.getBody().writeTo(new ByteArrayOutputStream()));
    verifyNoInteractions(contentService);
  }

  private static StorageBlob activeBlob() {
    StorageBlob blob = new StorageBlob();
    blob.setId(RESOURCE_ID);
    blob.setMediaType("text/plain");
    blob.setRefCount(1);
    return blob;
  }
}
