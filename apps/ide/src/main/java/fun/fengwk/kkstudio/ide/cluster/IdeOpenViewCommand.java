package fun.fengwk.kkstudio.ide.cluster;

import fun.fengwk.kkstudio.ide.dto.EnvironmentIdeOpenViewDTO;

/**
 * Internal owner command carrying the authenticated Studio request proof alongside the open intent.
 */
public record IdeOpenViewCommand(
    EnvironmentIdeOpenViewDTO request,
    String studioSessionProof,
    String studioOrigin,
    String ideOrigin) {

  @Override
  public String toString() {
    return "IdeOpenViewCommand[request="
        + request
        + ", studioSessionProof=<redacted>, studioOrigin="
        + studioOrigin
        + ", ideOrigin="
        + ideOrigin
        + "]";
  }
}
