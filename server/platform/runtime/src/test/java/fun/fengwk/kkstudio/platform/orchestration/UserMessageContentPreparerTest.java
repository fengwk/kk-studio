package fun.fengwk.kkstudio.platform.orchestration;

import static fun.fengwk.kkstudio.platform.orchestration.OrchestrationTestIds.nextId;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.resource.ResourceRef;
import fun.fengwk.kkstudio.harness.api.command.UserMessageCommandPayload;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageContent;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageRole;
import fun.fengwk.kkstudio.harness.api.session.AttachmentMessageContent;
import fun.fengwk.kkstudio.harness.api.session.ResourceMessageContent;
import fun.fengwk.kkstudio.harness.api.session.TextMessageContent;
import fun.fengwk.kkstudio.harness.model.ImageInputTier;
import fun.fengwk.kkstudio.platform.storage.service.SessionBlobRefManager;
import fun.fengwk.kkstudio.platform.storage.service.StorageBlobManager;
import fun.fengwk.kkstudio.platform.storage.service.StorageFileGrants;
import fun.fengwk.kkstudio.platform.storage.service.StorageUploadService;
import fun.fengwk.kkstudio.platform.storage.service.StorageUploadService.ReadyUpload;
import fun.fengwk.kkstudio.platform.storage.service.model.StorageBlob;
import fun.fengwk.kkstudio.platform.storage.service.model.StorageBlobState;

import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;

class UserMessageContentPreparerTest {
  private final StorageFileGrants grants = mock(StorageFileGrants.class);

  private UUID issued(Long blobId) {
    UUID token = UUID.randomUUID();
    when(grants.resolve(token)).thenReturn(Optional.of(blobId));
    return token;
  }

  @Test
  void truncatesOnlyTheIncomingMessageToTheStricterImageLimitAndAddsModelVisibleNote() {
    Long sessionId = nextId();
    Long firstImage = nextId();
    Long secondImage = nextId();
    Long thirdImage = nextId();
    UUID firstToken = issued(firstImage);
    UUID secondToken = issued(secondImage);
    UUID thirdToken = issued(thirdImage);
    SessionBlobRefManager refManager = mock(SessionBlobRefManager.class);
    StorageBlobManager blobManager = mock(StorageBlobManager.class);
    for (Long blobId : List.of(firstImage, secondImage, thirdImage)) {
      StorageBlob blob = mock(StorageBlob.class);
      when(blob.getState()).thenReturn(StorageBlobState.ACTIVE);
      when(blob.getMediaType()).thenReturn("image/png");
      when(blobManager.getBlob(blobId)).thenReturn(blob);
    }
    UserMessageContentPreparer preparer =
        new UserMessageContentPreparer(
            refManager,
            blobManager,
            mock(StorageUploadService.class),
            () -> ImageInputTier.P720,
            () -> 2,
            grants);
    UserMessageCommandPayload command =
        new UserMessageCommandPayload(
            new AgentMessage(
                AgentMessageRole.USER,
                List.of(
                    new TextMessageContent("Inspect these."),
                    ResourceMessageContent.media(
                        firstToken, "first.png", null, ImageInputTier.P720),
                    ResourceMessageContent.media(
                        secondToken, "second.png", null, ImageInputTier.P720),
                    ResourceMessageContent.media(
                        thirdToken, "third.png", null, ImageInputTier.P720))));

    AgentMessage prepared = preparer.prepare(nextId(), sessionId, messageOf(command), 1);
    List<AgentMessageContent> contents = prepared.contents();

    assertEquals(3, contents.size());
    assertInstanceOf(TextMessageContent.class, contents.get(0));
    assertEquals(firstToken, ((ResourceMessageContent) contents.get(1)).fileToken());
    verify(refManager).retainRef(sessionId, firstImage);
    verify(refManager, never()).retainRef(sessionId, secondImage);
    TextMessageContent note = assertInstanceOf(TextMessageContent.class, contents.get(2));
    assertTrue(note.text().contains("kept the first 1 images and omitted 2 additional image(s)"));
  }

  @Test
  void userSettingCapsImagesWhenProtocolLimitIsHigherOrUnknown() {
    Long sessionId = nextId();
    Long firstImage = nextId();
    Long secondImage = nextId();
    Long thirdImage = nextId();
    UUID firstToken = issued(firstImage);
    UUID secondToken = issued(secondImage);
    UUID thirdToken = issued(thirdImage);
    SessionBlobRefManager refManager = mock(SessionBlobRefManager.class);
    StorageBlobManager blobManager = mock(StorageBlobManager.class);
    for (Long blobId : List.of(firstImage, secondImage, thirdImage)) {
      StorageBlob blob = mock(StorageBlob.class);
      when(blob.getState()).thenReturn(StorageBlobState.ACTIVE);
      when(blob.getMediaType()).thenReturn("image/png");
      when(blobManager.getBlob(blobId)).thenReturn(blob);
    }
    UserMessageContentPreparer preparer =
        new UserMessageContentPreparer(
            refManager,
            blobManager,
            mock(StorageUploadService.class),
            () -> ImageInputTier.P720,
            () -> 2,
            grants);
    UserMessageCommandPayload command =
        new UserMessageCommandPayload(
            new AgentMessage(
                AgentMessageRole.USER,
                List.of(
                    ResourceMessageContent.media(
                        firstToken, "first.png", null, ImageInputTier.P720),
                    ResourceMessageContent.media(
                        secondToken, "second.png", null, ImageInputTier.P720),
                    ResourceMessageContent.media(
                        thirdToken, "third.png", null, ImageInputTier.P720))));

    List<AgentMessageContent> contents =
        preparer.prepare(nextId(), sessionId, messageOf(command), null).contents();

    assertEquals(3, contents.size());
    assertTrue(((TextMessageContent) contents.getLast()).text().contains("omitted 1 additional"));
  }

  @Test
  void ownedImageExhaustsBudgetAndExcessUploadIsConsumedWithoutGrant() {
    Long user = nextId();
    Long session = nextId();
    Long held = nextId();
    UUID token = issued(held);
    Long omitted = nextId();
    Long upload = nextId();
    var refs = mock(SessionBlobRefManager.class);
    var blobs = mock(StorageBlobManager.class);
    var uploads = mock(StorageUploadService.class);
    when(uploads.lockUploads(List.of(upload))).thenReturn(Set.of(omitted));
    when(uploads.lockReady(upload, user)).thenReturn(new ReadyUpload(omitted, "other.png"));
    for (Long id : List.of(held, omitted)) {
      var image = mock(StorageBlob.class);
      when(image.getState()).thenReturn(StorageBlobState.ACTIVE);
      when(image.getMediaType()).thenReturn("image/png");
      when(blobs.getBlob(id)).thenReturn(image);
    }
    var preparer =
        new UserMessageContentPreparer(
            refs, blobs, uploads, () -> ImageInputTier.P720, () -> 1, grants);
    var message =
        new AgentMessage(
            AgentMessageRole.USER,
            List.of(
                ResourceMessageContent.media(token, "held.png", null, null),
                new AttachmentMessageContent(upload, null)));
    var contents = preparer.prepare(user, session, message, null).contents();
    assertEquals(2, contents.size());
    assertEquals(token, ((ResourceMessageContent) contents.getFirst()).fileToken());
    assertTrue(((TextMessageContent) contents.getLast()).text().contains("omitted 1 additional"));
    verify(refs).retainRef(session, held);
    verify(uploads).delete(upload);
    verify(refs, never()).retainRef(session, omitted);
    verify(grants, never()).issue(omitted);
  }

  @Test
  void unknownReferenceRejectsMessageBeforeConsumingUpload() {
    Long user = nextId();
    Long session = nextId();
    Long held = nextId();
    UUID heldToken = issued(held);
    UUID unknownToken = UUID.randomUUID();
    Long omitted = nextId();
    Long upload = nextId();
    for (AgentMessageContent reference :
        List.of(
            new TextMessageContent(ResourceRef.sessionResourceUri(unknownToken)),
            ResourceMessageContent.media(unknownToken, "other.png", null, null))) {
      var refs = mock(SessionBlobRefManager.class);
      var blobs = mock(StorageBlobManager.class);
      var uploads = mock(StorageUploadService.class);
      when(uploads.lockReady(upload, user)).thenReturn(new ReadyUpload(omitted, "other.png"));
      for (Long id : List.of(held, omitted)) {
        StorageBlob image = mock(StorageBlob.class);
        when(image.getState()).thenReturn(StorageBlobState.ACTIVE);
        when(image.getMediaType()).thenReturn("image/png");
        when(blobs.getBlob(id)).thenReturn(image);
      }
      var preparer =
          new UserMessageContentPreparer(
              refs, blobs, uploads, () -> ImageInputTier.P720, () -> 1, grants);
      var message =
          new AgentMessage(
              AgentMessageRole.USER,
              List.of(
                  ResourceMessageContent.media(heldToken, "held.png", null, null),
                  new AttachmentMessageContent(upload, null),
                  reference));
      var command = new UserMessageCommandPayload(message);

      assertThrows(
          DomainException.class, () -> preparer.prepare(user, session, messageOf(command), null));
      verify(refs, never()).retainRef(session, omitted);
      verify(uploads, never()).delete(upload);
      verify(grants, never()).issue(omitted);
    }
  }

  @Test
  void rejectsUnknownTextTokenBeforeBlobLookup() {
    Long sessionId = nextId();
    UUID token = UUID.randomUUID();
    Long blobId = nextId();
    SessionBlobRefManager refs = mock(SessionBlobRefManager.class);
    StorageBlobManager blobs = mock(StorageBlobManager.class);
    UserMessageContentPreparer preparer =
        new UserMessageContentPreparer(
            refs,
            blobs,
            mock(StorageUploadService.class),
            () -> ImageInputTier.P720,
            () -> 2,
            grants);
    UserMessageCommandPayload command =
        new UserMessageCommandPayload(
            new AgentMessage(
                AgentMessageRole.USER,
                List.of(new TextMessageContent("See " + ResourceRef.sessionResourceUri(token)))));

    assertThrows(
        DomainException.class,
        () -> preparer.prepare(nextId(), sessionId, messageOf(command), null));

    verify(grants).resolve(token);
    verify(blobs, never()).getBlob(blobId);
  }

  @Test
  void retainsBlobReferencedByBodyWithoutRequiringAnExistingSessionHold() {
    Long blobId = nextId();
    Long session = nextId();
    UUID token = issued(blobId);
    var refs = mock(SessionBlobRefManager.class);
    var blobs = mock(StorageBlobManager.class);
    var blob = mock(StorageBlob.class);
    when(blob.getState()).thenReturn(StorageBlobState.ACTIVE);
    when(blobs.getBlob(blobId)).thenReturn(blob);
    var preparer =
        new UserMessageContentPreparer(
            refs,
            blobs,
            mock(StorageUploadService.class),
            () -> ImageInputTier.P720,
            () -> 2,
            grants);
    var input = AgentMessage.user("See " + ResourceRef.sessionResourceUri(token));

    assertEquals(input, preparer.prepare(nextId(), session, input, null));
    var order = inOrder(blobs, refs);
    order.verify(blobs).lockBlobs(new TreeSet<>(List.of(blobId)));
    order.verify(refs).retainRef(session, blobId);
  }

  /** 缺省图片档位在命令接受准备阶段来自当前系统设置，并被冻结进 durable resource。 */
  @Test
  void unspecifiedAttachmentTierUsesConfiguredSystemDefault() {
    Long uploadId = nextId();
    Long blobId = nextId();
    UUID token = UUID.randomUUID();
    when(grants.issue(blobId)).thenReturn(token);
    Long sessionId = nextId();
    Long userId = nextId();
    StorageBlob blob = mock(StorageBlob.class);
    when(blob.getState()).thenReturn(StorageBlobState.ACTIVE);
    when(blob.getMediaType()).thenReturn("image/png");
    StorageBlobManager blobManager = mock(StorageBlobManager.class);
    when(blobManager.getBlob(blobId)).thenReturn(blob);

    var uploads = mock(StorageUploadService.class);
    var refs = mock(SessionBlobRefManager.class);
    when(uploads.lockReady(uploadId, userId)).thenReturn(new ReadyUpload(blobId, "photo.png"));
    UserMessageContentPreparer preparer =
        new UserMessageContentPreparer(
            refs, blobManager, uploads, () -> ImageInputTier.ORIGINAL, () -> 20, grants);
    UserMessageCommandPayload command =
        new UserMessageCommandPayload(
            new AgentMessage(
                AgentMessageRole.USER, List.of(new AttachmentMessageContent(uploadId, null))));

    AgentMessage prepared = preparer.prepare(userId, sessionId, messageOf(command), null);

    ResourceMessageContent resource =
        assertInstanceOf(ResourceMessageContent.class, prepared.contents().getFirst());
    assertEquals(ImageInputTier.ORIGINAL, resource.imageTier());
    var order = inOrder(uploads, refs);
    order.verify(uploads).lockReady(uploadId, userId);
    order.verify(refs).retainRef(sessionId, blobId);
    order.verify(uploads).delete(uploadId);
  }

  @Test
  void copiesAuthoritativeUploadDimensionsIntoDurableResource() {
    Long uploadId = nextId();
    Long blobId = nextId();
    UUID token = UUID.randomUUID();
    when(grants.issue(blobId)).thenReturn(token);
    Long sessionId = nextId();
    Long userId = nextId();
    StorageBlob blob = mock(StorageBlob.class);
    when(blob.getState()).thenReturn(StorageBlobState.ACTIVE);
    when(blob.getMediaType()).thenReturn("image/png");
    StorageBlobManager blobManager = mock(StorageBlobManager.class);
    when(blobManager.getBlob(blobId)).thenReturn(blob);

    var uploads = mock(StorageUploadService.class);
    var refs = mock(SessionBlobRefManager.class);
    when(uploads.lockReady(uploadId, userId))
        .thenReturn(new ReadyUpload(blobId, "scan.png", 4032, 3024, 1280, 960));
    UserMessageContentPreparer preparer =
        new UserMessageContentPreparer(
            refs, blobManager, uploads, () -> ImageInputTier.P1080, () -> 20, grants);
    UserMessageCommandPayload command =
        new UserMessageCommandPayload(
            new AgentMessage(
                AgentMessageRole.USER,
                List.of(new AttachmentMessageContent(uploadId, ImageInputTier.P720))));

    AgentMessage prepared = preparer.prepare(userId, sessionId, messageOf(command), null);

    ResourceMessageContent resource =
        assertInstanceOf(ResourceMessageContent.class, prepared.contents().get(0));
    verify(uploads).lockReady(uploadId, userId);
    verify(refs).retainRef(sessionId, blobId);
    assertEquals("scan.png", resource.name());
    assertEquals(token, resource.fileToken());
    assertEquals(4032, resource.originalWidth());
    assertEquals(3024, resource.originalHeight());
    assertEquals(1280, resource.displayWidth());
    assertEquals(960, resource.displayHeight());
    assertEquals(ImageInputTier.P720, resource.imageTier());
  }

  private static AgentMessage messageOf(UserMessageCommandPayload command) {
    return command.message();
  }
}
