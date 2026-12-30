package fun.fengwk.kkstudio.platform.daemon.protocol;

import static fun.fengwk.kkstudio.platform.daemon.protocol.ControlProtocolFields.requireNoUnknown;
import static fun.fengwk.kkstudio.platform.daemon.protocol.ControlProtocolFields.requirePayload;
import static fun.fengwk.kkstudio.platform.daemon.protocol.ControlProtocolFields.requirePositiveId;
import static fun.fengwk.kkstudio.platform.daemon.protocol.ControlProtocolFields.requireText;
import static fun.fengwk.kkstudio.platform.daemon.protocol.ControlProtocolFields.requireUtf8Text;
import static fun.fengwk.kkstudio.platform.daemon.protocol.ControlProtocolFields.requireUuid;
import static fun.fengwk.kkstudio.platform.daemon.protocol.ControlProtocolValidator.MAX_P2P_FAILURE_BYTES;
import static fun.fengwk.kkstudio.platform.daemon.protocol.ControlProtocolValidator.MAX_STUN_URLS;
import static fun.fengwk.kkstudio.platform.daemon.protocol.ControlProtocolValidator.MAX_STUN_URL_BYTES;

import java.nio.charset.StandardCharsets;

final class ControlProtocolP2pChecks {

  private ControlProtocolP2pChecks() {}

  static void validateSignal(Envelope envelope) {
    requirePayload(envelope, Envelope.PayloadCase.P2P_SIGNAL, "P2P_SIGNAL");
    P2pSignal signal = envelope.getP2PSignal();
    requireNoUnknown(signal, "p2pSignal");
    requireUuid(true, signal.getSignalId(), "p2pSignal.signalId");
    switch (signal.getDescriptionCase()) {
      case OFFER -> {
        requireSdp(signal.getOffer(), "p2pSignal.offer");
        boolean hasEnvironment = signal.hasEnvironmentId();
        boolean hasInstance = !signal.getDaemonInstanceId().isEmpty();
        if (hasEnvironment || hasInstance) {
          requirePositiveId(hasEnvironment, signal.getEnvironmentId(), "p2pSignal.environmentId");
          requireUuid(hasInstance, signal.getDaemonInstanceId(), "p2pSignal.daemonInstanceId");
          if (!signal.getPeerKey().isEmpty() || signal.hasNetwork()) {
            throw new ControlProtocolException("Invalid P2P offer direction");
          }
        } else {
          if (signal.getPeerKey().size() != 32 || !signal.hasNetwork()) {
            throw new ControlProtocolException("Invalid forwarded P2P offer");
          }
          validateP2pNetwork(signal.getNetwork());
        }
      }
      case ANSWER -> {
        requireSdp(signal.getAnswer(), "p2pSignal.answer");
        requireSignalReplyFieldsEmpty(signal);
      }
      case FAILURE -> {
        requireUtf8Text(
            true, signal.getFailure(), "p2pSignal.failure", MAX_P2P_FAILURE_BYTES, true);
        requireSignalReplyFieldsEmpty(signal);
      }
      case DESCRIPTION_NOT_SET -> throw new ControlProtocolException(
          "P2P signal description is required");
    }
  }

  private static void validateP2pNetwork(P2pNetwork network) {
    if (network.getDaemonUdpPort() < 0
        || network.getDaemonUdpPort() > 65535
        || network.getStunUrlsCount() > MAX_STUN_URLS) {
      throw new ControlProtocolException("Invalid P2P network settings");
    }
    for (String url : network.getStunUrlsList()) {
      requireUtf8Text(true, url, "p2pSignal.network.stunUrl", MAX_STUN_URL_BYTES, true);
    }
  }

  private static void requireSignalReplyFieldsEmpty(P2pSignal signal) {
    if (signal.hasEnvironmentId()
        || !signal.getDaemonInstanceId().isEmpty()
        || !signal.getPeerKey().isEmpty()
        || signal.hasNetwork()) {
      throw new ControlProtocolException("Unexpected routing fields on P2P reply");
    }
  }

  private static void requireSdp(String sdp, String path) {
    requireText(true, sdp, path, 16_384, true);
    if (sdp.getBytes(StandardCharsets.UTF_8).length > 16_384) {
      throw new ControlProtocolException(path + " exceeds its limit");
    }
  }
}
