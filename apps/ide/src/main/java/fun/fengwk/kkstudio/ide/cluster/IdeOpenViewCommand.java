package fun.fengwk.kkstudio.ide.cluster;

import fun.fengwk.kkstudio.ide.dto.EnvironmentIdeOpenViewDTO;

import java.util.Objects;

/**
 * Internal owner command carrying the authenticated Studio session digest alongside the open
 * intent.
 */
public record IdeOpenViewCommand(
    EnvironmentIdeOpenViewDTO request,
    String studioSessionDigest,
    String studioOrigin,
    String ideOrigin) {

  public IdeOpenViewCommand {
    Objects.requireNonNull(request, "request");
    Objects.requireNonNull(studioSessionDigest, "studioSessionDigest");
    if (!studioSessionDigest.matches("[0-9a-f]{64}")) {
      throw new IllegalArgumentException("studioSessionDigest must be a lowercase SHA-256 digest");
    }
    Objects.requireNonNull(studioOrigin, "studioOrigin");
    Objects.requireNonNull(ideOrigin, "ideOrigin");
  }

  @Override
  public String toString() {
    return "IdeOpenViewCommand[request="
        + request
        + ", studioSessionDigest=<redacted>, studioOrigin="
        + studioOrigin
        + ", ideOrigin="
        + ideOrigin
        + "]";
  }
}
