package fun.fengwk.kkstudio.studio.http;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.studio.BranchDeletion;
import fun.fengwk.kkstudio.studio.ChatSpaceInput;
import fun.fengwk.kkstudio.studio.dto.BranchDeleteDTO;

@RestController
public class BranchDeletionController {
  private final BranchDeletion deletion;

  public BranchDeletionController(BranchDeletion deletion) {
    this.deletion = deletion;
  }

  @DeleteMapping("/api/chat-spaces/{spaceId}/threads/{threadId}")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  public void delete(
      StudioPrincipal actor,
      @PathVariable Long spaceId,
      @PathVariable Long threadId,
      @RequestBody BranchDeleteDTO request) {
    ChatSpaceInput.requireId(spaceId);
    ChatSpaceInput.requireId(threadId);
    if (request.lastBranch() == null) {
      throw DomainException.validation(
          "lastBranch", "Confirm whether the session will also be deleted");
    }
    deletion.delete(
        actor.userId(), spaceId, threadId, request.confirmation(), request.lastBranch());
  }
}
