package fun.fengwk.kkstudio.chatspace;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import fun.fengwk.kkstudio.chatspace.ChatSpaceWorkspaces.RebuildScope;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.hash.Sha256;
import fun.fengwk.kkstudio.platform.harness.access.WorkspaceMergeRuntimeQuery;

import java.nio.charset.StandardCharsets;
import java.util.UUID;

/** Only called under the placement and public-root admission locks. */
@Repository
class ChatSpaceRebuildConfirmations {
  private final JdbcClient jdbc;
  private final WorkspaceMergeRuntimeQuery threads;

  ChatSpaceRebuildConfirmations(JdbcClient jdbc, WorkspaceMergeRuntimeQuery threads) {
    this.jdbc = jdbc;
    this.threads = threads;
  }

  UUID issue(RebuildScope scope) {
    UUID token = UUID.randomUUID();
    bind(
            """
      insert into chat_space_rebuild_confirmation(space_id,actor_id,session_id,thread_id,token,scope_hash,expires_at)
      values (:space,:actor,:session,:thread,:token,:hash,clock_timestamp()+interval '5 minutes')
      on conflict (space_id,actor_id,session_id) do update set
        thread_id=excluded.thread_id,token=excluded.token,scope_hash=excluded.scope_hash,
        expires_at=excluded.expires_at,updated_at=clock_timestamp()
      """,
            scope,
            token)
        .update();
    return token;
  }

  void consume(RebuildScope scope, UUID token) {
    int claimed =
        bind(
                """
      delete from chat_space_rebuild_confirmation
      where space_id=:space and actor_id=:actor and session_id=:session and thread_id=:thread
        and token=:token and scope_hash=:hash and expires_at>clock_timestamp()
      """,
                scope,
                token)
            .update();
    if (claimed != 1) {
      throw DomainException.conflict(
          "WORKSPACE_CONFIRMATION_REQUIRED", "Preview and confirm the current rebuild scope");
    }
  }

  private JdbcClient.StatementSpec bind(String sql, RebuildScope scope, UUID token) {
    var target = scope.target();
    StringBuilder state =
        new StringBuilder()
            .append(target.environmentId())
            .append(':')
            .append(scope.stamp().daemonInstanceId())
            .append(':')
            .append(scope.reason())
            .append(':')
            .append(scope.roots());
    for (var root : threads.findThreads(scope.roots())) {
      state.append(':').append(root.id()).append('=').append(root.headEntryId());
    }
    state.append(':').append(target.cwd());
    return jdbc.sql(sql)
        .param("space", scope.space())
        .param("actor", scope.actor())
        .param("session", target.sessionId())
        .param("thread", target.threadId())
        .param("token", token)
        .param("hash", Sha256.hex(state.toString().getBytes(StandardCharsets.UTF_8)));
  }
}
