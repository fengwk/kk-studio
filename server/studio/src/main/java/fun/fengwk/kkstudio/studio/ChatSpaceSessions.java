package fun.fengwk.kkstudio.studio;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.api.RenameSessionCommand;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.platform.harness.access.HarnessPlacementQuery;

/** Serializes Session metadata changes with ChatSpace directory edits. */
@Service
public class ChatSpaceSessions {
  private final ChatSpaceService spaces;
  private final JdbcClient jdbc;
  private final HarnessRuntime harness;
  private final HarnessPlacementQuery harnessQueries;

  public ChatSpaceSessions(
      ChatSpaceService spaces,
      JdbcClient jdbc,
      HarnessRuntime harness,
      HarnessPlacementQuery harnessQueries) {
    this.spaces = spaces;
    this.jdbc = jdbc;
    this.harness = harness;
    this.harnessQueries = harnessQueries;
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public void rename(Long actor, Long space, ChatSpaceDirectory.Rename command) {
    spaces.lockMember(actor, space);
    Long session = command.id();
    if (command.expectedValue() == null) {
      throw DomainException.validation("expectedTitle", "Original title is required");
    }
    jdbc.sql(
            """
        select i.session_id from space_session i
          where i.space_id = :space and i.session_id = :session for update of i
        """)
        .param("space", space)
        .param("session", session)
        .query(Long.class)
        .optional()
        .orElseThrow(ChatSpaceService::notFound);
    String current = harnessQueries.lockSessionTitle(session);
    RenameSessionCommand rename;
    try {
      rename = new RenameSessionCommand(session, command.value());
    } catch (IllegalArgumentException invalid) {
      throw DomainException.validation("title", invalid.getMessage());
    }
    if (current.equals(rename.name())) {
      return;
    }
    ChatSpaceDirectory.requireOriginal(current, command.expectedValue());
    harness.renameSession(rename);
    spaces.directoryChanged(space);
  }
}
