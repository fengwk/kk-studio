package fun.fengwk.kkstudio.platform.orchestration;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageContent;
import fun.fengwk.kkstudio.harness.api.session.TempFileMessageContent;
import fun.fengwk.kkstudio.harness.api.session.TempReceiptMessageContent;
import fun.fengwk.kkstudio.platform.temp.TempUploadReceipt.Binding;
import fun.fengwk.kkstudio.platform.temp.TempUploadReceiptService;

import java.util.TreeMap;
import java.util.UUID;
import java.util.function.Supplier;

/** Admission-only replacement of receipt proofs, ordered by receipt ID before locking rows. */
final class TempMessageAttachments {
  private TempMessageAttachments() {}

  static AgentMessage consume(
      TempUploadReceiptService store,
      AgentMessage message,
      UUID sessionId,
      UUID threadId,
      Supplier<Binding> target) {
    var resolved = new TreeMap<UUID, TempFileMessageContent>();
    for (var content : message.contents()) {
      if (content instanceof TempReceiptMessageContent receipt) {
        if (resolved.containsKey(receipt.receiptId())) {
          throw DomainException.validation("contents", "Duplicate Temp attachment receipt");
        }
        resolved.put(receipt.receiptId(), null);
      }
    }
    if (resolved.isEmpty()) {
      return message;
    }
    Binding binding = target.get();
    if (binding == null) {
      throw DomainException.validation(
          "contents", "Temp attachments require a locked Environment placement");
    }
    UUID rootThreadId = binding.targetThreadId() == null ? threadId : binding.targetThreadId();
    resolved.replaceAll(
        (id, unused) -> {
          var ref = store.consume(id, binding, sessionId, rootThreadId);
          return new TempFileMessageContent(id, ref.filename(), ref.relativePath());
        });
    return new AgentMessage(
        message.role(),
        message.contents().stream()
            .<AgentMessageContent>map(
                content ->
                    content instanceof TempReceiptMessageContent receipt
                        ? resolved.get(receipt.receiptId())
                        : content)
            .toList());
  }
}
