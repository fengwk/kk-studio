package fun.fengwk.kkstudio.platform.daemon.protocol;

import static fun.fengwk.kkstudio.platform.daemon.protocol.ControlProtocolFields.MEDIA_TYPE_PATTERN;
import static fun.fengwk.kkstudio.platform.daemon.protocol.ControlProtocolFields.SHA256_LOWER_PATTERN;
import static fun.fengwk.kkstudio.platform.daemon.protocol.ControlProtocolFields.requireInt64;
import static fun.fengwk.kkstudio.platform.daemon.protocol.ControlProtocolFields.requirePattern;
import static fun.fengwk.kkstudio.platform.daemon.protocol.ControlProtocolFields.requirePayload;
import static fun.fengwk.kkstudio.platform.daemon.protocol.ControlProtocolFields.requireUtf8Text;
import static fun.fengwk.kkstudio.platform.daemon.protocol.ControlProtocolFields.requireUuid;

import java.util.Base64;

final class TempPublicationChecks {
  private TempPublicationChecks() {}

  static void validate(Envelope envelope) {
    if (envelope.getMessageType() == MessageType.TEMP_PUBLICATION_RESULT) {
      requirePayload(
          envelope, Envelope.PayloadCase.TEMP_PUBLICATION_RESULT, "TEMP_PUBLICATION_RESULT");
      var result = envelope.getTempPublicationResult();
      requireUuid(true, result.getRequestId(), "tempPublicationResult.requestId");
      if (result.hasReceiptId()) {
        requireUuid(true, result.getReceiptId(), "tempPublicationResult.receiptId");
      }
      return;
    }
    requirePayload(envelope, Envelope.PayloadCase.TEMP_PUBLICATION, "TEMP_PUBLICATION");
    var report = envelope.getTempPublication();
    requireUuid(true, report.getRequestId(), "tempPublication.requestId");
    requireUuid(true, report.getOperationId(), "tempPublication.operationId");
    requireUuid(true, report.getManagedEntryId(), "tempPublication.managedEntryId");
    requireUtf8Text(true, report.getFilename(), "tempPublication.filename", 240, true);
    requireUtf8Text(true, report.getRelativePath(), "tempPublication.relativePath", 512, true);
    if (report.getFilename().indexOf('\0') >= 0 || report.getRelativePath().indexOf('\0') >= 0) {
      throw new ControlProtocolException("invalid Temp filename or path");
    }
    requireInt64(
        report.hasSizeBytes(), report.getSizeBytes(), "tempPublication.sizeBytes", 0, 2L << 30);
    requireInt64(true, report.getExpiresAtMs(), "tempPublication.expiresAtMs", 1, Long.MAX_VALUE);
    requirePattern(true, report.getSha256(), "tempPublication.sha256", SHA256_LOWER_PATTERN);
    requirePattern(true, report.getMediaType(), "tempPublication.mediaType", MEDIA_TYPE_PATTERN);
    String ref = report.getTicketRef();
    try {
      if (ref.length() != 43) {
        throw new IllegalArgumentException();
      }
      byte[] bytes = Base64.getUrlDecoder().decode(ref);
      if (bytes.length != 32
          || !Base64.getUrlEncoder().withoutPadding().encodeToString(bytes).equals(ref)) {
        throw new IllegalArgumentException();
      }
    } catch (IllegalArgumentException invalid) {
      throw new ControlProtocolException("invalid tempPublication.ticketRef");
    }
  }
}
