package fun.fengwk.kkstudio.platform.orchestration;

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
import fun.fengwk.kkstudio.harness.api.command.NewThreadCommand;
import fun.fengwk.kkstudio.harness.api.command.UserMessageCommandPayload;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageContent;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageRole;
import fun.fengwk.kkstudio.harness.api.session.AttachmentMessageContent;
import fun.fengwk.kkstudio.harness.api.session.ResourceMessageContent;
import fun.fengwk.kkstudio.harness.api.session.TextMessageContent;
import fun.fengwk.kkstudio.harness.codec.ThreadCommandPayloadJsonCodec;
import fun.fengwk.kkstudio.harness.model.ImageInputTier;
import fun.fengwk.kkstudio.platform.storage.service.SessionBlobRefManager;
import fun.fengwk.kkstudio.platform.storage.service.StorageBlobManager;
import fun.fengwk.kkstudio.platform.storage.service.StorageUploadService;
import fun.fengwk.kkstudio.platform.storage.service.StorageUploadService.ReadyUpload;
import fun.fengwk.kkstudio.platform.storage.service.model.StorageBlob;
import fun.fengwk.kkstudio.platform.storage.service.model.StorageBlobState;

import java.util.List;
import java.util.UUID;

class UserMessageContentPreparerTest {

  @Test
  void truncatesOnlyTheIncomingMessageToTheStricterImageLimitAndAddsModelVisibleNote() {
    UUID sessionId = UUID.randomUUID();
    UUID firstImage = UUID.randomUUID();
    UUID secondImage = UUID.randomUUID();
    UUID thirdImage = UUID.randomUUID();
    SessionBlobRefManager refManager = mock(SessionBlobRefManager.class);
    StorageBlobManager blobManager = mock(StorageBlobManager.class);
    for (UUID blobId : List.of(firstImage, secondImage, thirdImage)) {
      when(refManager.contains(sessionId, blobId)).thenReturn(true);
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
            () -> 2);
    NewThreadCommand command =
        new NewThreadCommand(
            new UserMessageCommandPayload(
                new AgentMessage(
                    AgentMessageRole.USER,
                    List.of(
                        new TextMessageContent("Inspect these."),
                        ResourceMessageContent.media(
                            firstImage, "first.png", null, ImageInputTier.P720),
                        ResourceMessageContent.media(
                            secondImage, "second.png", null, ImageInputTier.P720),
                        ResourceMessageContent.media(
                            thirdImage, "third.png", null, ImageInputTier.P720)))),
            UUID.randomUUID(),
            ThreadCommandPayloadJsonCodec.requestHash(
                new UserMessageCommandPayload(
                    new AgentMessage(
                        AgentMessageRole.USER,
                        List.of(
                            new TextMessageContent("Inspect these."),
                            ResourceMessageContent.media(
                                firstImage, "first.png", null, ImageInputTier.P720),
                            ResourceMessageContent.media(
                                secondImage, "second.png", null, ImageInputTier.P720),
                            ResourceMessageContent.media(
                                thirdImage, "third.png", null, ImageInputTier.P720))))));

    NewThreadCommand prepared =
        preparer.prepare(UUID.randomUUID(), sessionId, List.of(command), 1).getFirst();
    List<AgentMessageContent> contents =
        ((UserMessageCommandPayload) prepared.payload()).message().contents();

    assertEquals(3, contents.size());
    assertInstanceOf(TextMessageContent.class, contents.get(0));
    assertEquals(firstImage, ((ResourceMessageContent) contents.get(1)).blobId());
    TextMessageContent note = assertInstanceOf(TextMessageContent.class, contents.get(2));
    assertTrue(note.text().contains("kept the first 1 images and omitted 2 additional image(s)"));
  }

  @Test
  void userSettingCapsImagesWhenProtocolLimitIsHigherOrUnknown() {
    UUID sessionId = UUID.randomUUID();
    UUID firstImage = UUID.randomUUID();
    UUID secondImage = UUID.randomUUID();
    UUID thirdImage = UUID.randomUUID();
    SessionBlobRefManager refManager = mock(SessionBlobRefManager.class);
    StorageBlobManager blobManager = mock(StorageBlobManager.class);
    for (UUID blobId : List.of(firstImage, secondImage, thirdImage)) {
      when(refManager.contains(sessionId, blobId)).thenReturn(true);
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
            () -> 2);
    NewThreadCommand command =
        new NewThreadCommand(
            new UserMessageCommandPayload(
                new AgentMessage(
                    AgentMessageRole.USER,
                    List.of(
                        ResourceMessageContent.media(
                            firstImage, "first.png", null, ImageInputTier.P720),
                        ResourceMessageContent.media(
                            secondImage, "second.png", null, ImageInputTier.P720),
                        ResourceMessageContent.media(
                            thirdImage, "third.png", null, ImageInputTier.P720)))),
            UUID.randomUUID(),
            ThreadCommandPayloadJsonCodec.requestHash(
                new UserMessageCommandPayload(
                    new AgentMessage(
                        AgentMessageRole.USER,
                        List.of(
                            ResourceMessageContent.media(
                                firstImage, "first.png", null, ImageInputTier.P720),
                            ResourceMessageContent.media(
                                secondImage, "second.png", null, ImageInputTier.P720),
                            ResourceMessageContent.media(
                                thirdImage, "third.png", null, ImageInputTier.P720))))));

    List<AgentMessageContent> contents =
        ((UserMessageCommandPayload)
                preparer
                    .prepare(UUID.randomUUID(), sessionId, List.of(command), null)
                    .getFirst()
                    .payload())
            .message()
            .contents();

    assertEquals(3, contents.size());
    assertTrue(((TextMessageContent) contents.getLast()).text().contains("omitted 1 additional"));
  }

  @Test
  void ownedImageUsesTheBudgetAndOmittedUploadCannotAuthorizeLaterReferences() {
    UUID user = UUID.randomUUID();
    UUID session = UUID.randomUUID();
    UUID held = UUID.randomUUID();
    UUID omitted = UUID.randomUUID();
    UUID upload = UUID.randomUUID();
    for (AgentMessageContent reference :
        List.of(
            new TextMessageContent(ResourceRef.sessionResourceUri(omitted)),
            ResourceMessageContent.media(omitted, "other.png", null, null))) {
      var refs = mock(SessionBlobRefManager.class);
      var blobs = mock(StorageBlobManager.class);
      var uploads = mock(StorageUploadService.class);
      when(refs.contains(session, held)).thenReturn(true);
      when(uploads.lockReady(upload, user)).thenReturn(new ReadyUpload(omitted, "other.png"));
      for (UUID id : List.of(held, omitted)) {
        StorageBlob image = mock(StorageBlob.class);
        when(image.getState()).thenReturn(StorageBlobState.ACTIVE);
        when(image.getMediaType()).thenReturn("image/png");
        when(blobs.getBlob(id)).thenReturn(image);
      }
      var preparer =
          new UserMessageContentPreparer(refs, blobs, uploads, () -> ImageInputTier.P720, () -> 1);
      var message =
          new AgentMessage(
              AgentMessageRole.USER,
              List.of(
                  ResourceMessageContent.media(held, "held.png", null, null),
                  new AttachmentMessageContent(upload, null),
                  reference));
      var command =
          new NewThreadCommand(
              new UserMessageCommandPayload(message),
              UUID.randomUUID(),
              ThreadCommandPayloadJsonCodec.requestHash(new UserMessageCommandPayload(message)));

      assertThrows(
          DomainException.class, () -> preparer.prepare(user, session, List.of(command), null));
      verify(refs, never()).retainRef(session, omitted);
      verify(uploads).delete(upload);
      verify(refs).contains(session, omitted);
    }
  }

  @Test
  void rejectsUnheldTextReferenceBeforeBlobLookup() {
    UUID sessionId = UUID.randomUUID();
    UUID blobId = UUID.randomUUID();
    SessionBlobRefManager refs = mock(SessionBlobRefManager.class);
    StorageBlobManager blobs = mock(StorageBlobManager.class);
    UserMessageContentPreparer preparer =
        new UserMessageContentPreparer(
            refs, blobs, mock(StorageUploadService.class), () -> ImageInputTier.P720, () -> 2);
    NewThreadCommand command =
        new NewThreadCommand(
            new UserMessageCommandPayload(
                new AgentMessage(
                    AgentMessageRole.USER,
                    List.of(
                        new TextMessageContent("See " + ResourceRef.sessionResourceUri(blobId))))),
            UUID.randomUUID(),
            ThreadCommandPayloadJsonCodec.requestHash(
                new UserMessageCommandPayload(
                    new AgentMessage(
                        AgentMessageRole.USER,
                        List.of(
                            new TextMessageContent(
                                "See " + ResourceRef.sessionResourceUri(blobId)))))));

    assertThrows(
        DomainException.class,
        () -> preparer.prepare(UUID.randomUUID(), sessionId, List.of(command), null));

    verify(refs).contains(sessionId, blobId);
    verify(blobs, never()).getBlob(blobId);
  }

  /** 缺省图片档位在命令接受准备阶段来自当前系统设置，并被冻结进 durable resource。 */
  @Test
  void unspecifiedAttachmentTierUsesConfiguredSystemDefault() {
    UUID uploadId = UUID.randomUUID();
    UUID blobId = UUID.randomUUID();
    UUID sessionId = UUID.randomUUID();
    UUID userId = UUID.randomUUID();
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
            refs, blobManager, uploads, () -> ImageInputTier.ORIGINAL, () -> 20);
    NewThreadCommand command =
        new NewThreadCommand(
            new UserMessageCommandPayload(
                new AgentMessage(
                    AgentMessageRole.USER, List.of(new AttachmentMessageContent(uploadId, null)))),
            UUID.randomUUID(),
            ThreadCommandPayloadJsonCodec.requestHash(
                new UserMessageCommandPayload(
                    new AgentMessage(
                        AgentMessageRole.USER,
                        List.of(new AttachmentMessageContent(uploadId, null))))));

    NewThreadCommand prepared =
        preparer.prepare(userId, sessionId, List.of(command), null).getFirst();

    ResourceMessageContent resource =
        assertInstanceOf(
            ResourceMessageContent.class,
            ((UserMessageCommandPayload) prepared.payload()).message().contents().getFirst());
    assertEquals(ImageInputTier.ORIGINAL, resource.imageTier());
    var order = inOrder(uploads, refs);
    order.verify(uploads).lockReady(uploadId, userId);
    order.verify(refs).retainRef(sessionId, blobId);
    order.verify(uploads).delete(uploadId);
  }

  @Test
  void copiesAuthoritativeUploadDimensionsIntoDurableResource() {
    UUID uploadId = UUID.randomUUID();
    UUID blobId = UUID.randomUUID();
    UUID sessionId = UUID.randomUUID();
    UUID userId = UUID.randomUUID();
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
            refs, blobManager, uploads, () -> ImageInputTier.P1080, () -> 20);
    NewThreadCommand command =
        new NewThreadCommand(
            new UserMessageCommandPayload(
                new AgentMessage(
                    AgentMessageRole.USER,
                    List.of(new AttachmentMessageContent(uploadId, ImageInputTier.P720)))),
            UUID.randomUUID(),
            ThreadCommandPayloadJsonCodec.requestHash(
                new UserMessageCommandPayload(
                    new AgentMessage(
                        AgentMessageRole.USER,
                        List.of(new AttachmentMessageContent(uploadId, ImageInputTier.P720))))));

    NewThreadCommand prepared = preparer.prepare(userId, sessionId, List.of(command), null).get(0);

    ResourceMessageContent resource =
        assertInstanceOf(
            ResourceMessageContent.class,
            ((UserMessageCommandPayload) prepared.payload()).message().contents().get(0));
    verify(uploads).lockReady(uploadId, userId);
    verify(refs).retainRef(sessionId, blobId);
    assertEquals("scan.png", resource.name());
    assertEquals(blobId, resource.blobId());
    assertEquals(4032, resource.originalWidth());
    assertEquals(3024, resource.originalHeight());
    assertEquals(1280, resource.displayWidth());
    assertEquals(960, resource.displayHeight());
    assertEquals(ImageInputTier.P720, resource.imageTier());
  }
}
