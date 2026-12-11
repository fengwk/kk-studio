package fun.fengwk.kkstudio.ide.dto;

import java.util.List;

/** Public STUN endpoints used by the browser when opening an IDE data connection. */
public record EnvironmentIdeP2pDTO(List<String> stunUrls) {
  public EnvironmentIdeP2pDTO {
    stunUrls = List.copyOf(stunUrls);
  }
}
