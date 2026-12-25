package fun.fengwk.kkstudio.platform.orchestration;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.api.command.NewThreadCommand;
import fun.fengwk.kkstudio.harness.api.command.UserMessageCommandPayload;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageContent;
import fun.fengwk.kkstudio.harness.api.session.TempFileMessageContent;
import fun.fengwk.kkstudio.harness.api.session.TempReceiptMessageContent;
import fun.fengwk.kkstudio.platform.temp.TempUploadReceipt.Binding;
import fun.fengwk.kkstudio.platform.temp.TempUploadReceiptService;

import java.util.List;
import java.util.TreeMap;
import java.util.UUID;
import java.util.function.Supplier;

/** Admission-only replacement of receipt proofs, ordered by receipt ID before locking rows. */
final class TempMessageAttachments {
  private TempMessageAttachments() {}

  static List<NewThreadCommand> consume(
      TempUploadReceiptService store,
      List<NewThreadCommand> commands,
      UUID sessionId,
      Supplier<Binding> target) {
    var resolved = new TreeMap<UUID, TempFileMessageContent>();
    for (var command : commands) {
      if (command.payload() instanceof UserMessageCommandPayload user) {
        for (var content : user.message().contents()) {
          if (content instanceof TempReceiptMessageContent receipt) {
            if (resolved.containsKey(receipt.receiptId())) {
              throw DomainException.validation("contents", "Duplicate Temp attachment receipt");
            }
            resolved.put(receipt.receiptId(), null);
          }
        }
      }
    }
    if (resolved.isEmpty()) {
      return commands;
    }
    Binding binding = target.get();
    if (binding == null) {
      throw DomainException.validation(
          "contents", "Temp attachments require a locked Environment placement");
    }
    resolved.replaceAll(
        (id, unused) -> {
          var ref = store.consume(id, binding, sessionId);
          return new TempFileMessageContent(id, ref.filename(), ref.relativePath());
        });
    return commands.stream()
        .map(
            command -> {
              if (!(command.payload() instanceof UserMessageCommandPayload user)) {
                return command;
              }
              var contents =
                  user.message().contents().stream()
                      .<AgentMessageContent>map(
                          content ->
                              content instanceof TempReceiptMessageContent receipt
                                  ? resolved.get(receipt.receiptId())
                                  : content)
                      .toList();
              return new NewThreadCommand(
                  new UserMessageCommandPayload(new AgentMessage(user.message().role(), contents)),
                  command.idempotencyKey(),
                  command.requestHash());
            })
        .toList();
  }
}
