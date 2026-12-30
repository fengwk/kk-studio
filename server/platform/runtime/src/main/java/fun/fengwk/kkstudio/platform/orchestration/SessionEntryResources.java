package fun.fengwk.kkstudio.platform.orchestration;

import fun.fengwk.kkstudio.common.resource.ResourceUri;
import fun.fengwk.kkstudio.harness.api.history.AssistantAbortedPayload;
import fun.fengwk.kkstudio.harness.api.history.CustomMessagePayload;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.EntryPayload;
import fun.fengwk.kkstudio.harness.api.history.MessagePayload;
import fun.fengwk.kkstudio.harness.api.history.NativeLaunchPayload;
import fun.fengwk.kkstudio.harness.api.history.NativeTerminalPayload;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageContent;
import fun.fengwk.kkstudio.harness.api.session.JsonMessageContent;
import fun.fengwk.kkstudio.harness.api.session.ResourceMessageContent;
import fun.fengwk.kkstudio.harness.api.session.TextMessageContent;
import fun.fengwk.kkstudio.harness.api.session.ToolResultMessageContent;
import fun.fengwk.kkstudio.platform.storage.service.SessionBlobRefManager;
import fun.fengwk.kkstudio.platform.storage.service.StorageBlobManager;
import fun.fengwk.kkstudio.platform.storage.service.StorageFileGrants;

import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;

/** Shared scan of blob resources referenced by persisted Session Entry messages. */
final class SessionEntryResources {

  private SessionEntryResources() {}

  static void retainCopied(
      StorageBlobManager blobManager,
      SessionBlobRefManager refs,
      StorageFileGrants grants,
      Long target,
      List<Entry> entries) {
    var blobs = new TreeSet<Long>();
    for (UUID token : fileTokens(entries)) {
      grants.resolve(token).ifPresent(blobs::add);
    }
    blobManager.lockBlobs(blobs);
    for (Long blob : blobs) {
      refs.retainRef(target, blob);
    }
  }

  /** Scans structured resources and links in persisted message bodies. */
  static List<UUID> fileTokens(Collection<Entry> entries) {
    Set<UUID> resources = new TreeSet<>();
    for (Entry entry : entries) {
      EntryPayload payload = entry.payload();
      List<AgentMessageContent> contents =
          switch (payload) {
            case MessagePayload message -> message.message().contents();
            case CustomMessagePayload message -> message.message().contents();
            case AssistantAbortedPayload message -> message.message().contents();
            case NativeLaunchPayload launch -> contentsOf(launch.input());
            case NativeTerminalPayload terminal -> contentsOf(terminal.unansweredInput());
            default -> List.of();
          };
      collect(contents, resources);
    }
    return List.copyOf(resources);
  }

  private static List<AgentMessageContent> contentsOf(List<AgentMessage> messages) {
    return messages.stream().flatMap(message -> message.contents().stream()).toList();
  }

  private static void collect(List<AgentMessageContent> contents, Set<UUID> resources) {
    for (AgentMessageContent content : contents) {
      if (content instanceof ResourceMessageContent resource) {
        resources.add(resource.fileToken());
      } else if (content instanceof ToolResultMessageContent result) {
        collect(result.contents(), resources);
      } else if (content instanceof TextMessageContent text) {
        resources.addAll(ResourceUri.referencedFiles(text.text()));
      } else if (content instanceof JsonMessageContent json) {
        resources.addAll(ResourceUri.referencedFiles(json.json()));
      }
    }
  }
}
