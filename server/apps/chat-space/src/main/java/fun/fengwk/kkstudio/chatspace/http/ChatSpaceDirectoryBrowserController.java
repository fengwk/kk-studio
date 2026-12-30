package fun.fengwk.kkstudio.chatspace.http;

import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import fun.fengwk.kkstudio.chatspace.ChatSpaceDirectoryBrowser;
import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.environment.preparation.HostDirectoryPage;
import fun.fengwk.kkstudio.platform.environment.preparation.HostDirectoryQuery;

/** HTTP adapter for ChatSpace directory browsing. */
@RestController
public class ChatSpaceDirectoryBrowserController {
  private final ChatSpaceDirectoryBrowser browser;

  public ChatSpaceDirectoryBrowserController(ChatSpaceDirectoryBrowser browser) {
    this.browser = browser;
  }

  @PostMapping("/api/chat-spaces/{spaceId}/environments/{environmentId}/directories")
  public ResponseEntity<HostDirectoryPage> directories(
      StudioPrincipal actor,
      @PathVariable Long spaceId,
      @PathVariable Long environmentId,
      @RequestBody HostDirectoryQuery query) {
    var page = browser.directories(actor.userId(), spaceId, environmentId, query);
    return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(page);
  }
}
