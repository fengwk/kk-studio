package fun.fengwk.kkstudio.studio.workbench;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.studio.ChatSpaceInput;

@RestController
public class WorkbenchThreadController {
  private final WorkbenchThreads threads;

  public WorkbenchThreadController(WorkbenchThreads threads) {
    this.threads = threads;
  }

  @GetMapping("/api/workbench/threads/{threadId}")
  public WorkbenchThreads.Location resolve(StudioPrincipal actor, @PathVariable String threadId) {
    return threads.resolve(actor.userId(), ChatSpaceInput.id(threadId));
  }
}
