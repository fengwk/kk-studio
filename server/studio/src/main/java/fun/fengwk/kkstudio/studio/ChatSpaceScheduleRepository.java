package fun.fengwk.kkstudio.studio;

import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.json.StrictJson;
import fun.fengwk.kkstudio.common.number.DecimalLongs;
import fun.fengwk.kkstudio.platform.harness.access.WorkspaceMode;
import fun.fengwk.kkstudio.studio.schedule.ScheduleDefinition;
import fun.fengwk.kkstudio.studio.schedule.ScheduleRun;
import fun.fengwk.kkstudio.studio.schedule.ScheduleRunOutcome;
import fun.fengwk.kkstudio.studio.schedule.ScheduleRunPage;
import fun.fengwk.kkstudio.studio.schedule.ScheduleTarget;
import fun.fengwk.kkstudio.studio.schedule.ScheduleTargetType;
import fun.fengwk.kkstudio.studio.schedule.ScheduleTrigger;
import fun.fengwk.kkstudio.work.DurableWorkQueries;

import java.nio.charset.StandardCharsets;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
class ChatSpaceScheduleRepository {

  private static final int RETAINED_RUNS = 100;
  private static final String SCHEDULE_COLUMNS =
      "s.id,coalesce(s.root_space_id,f.space_id,p.space_id) space_id,s.title,s.message,s.enabled,s.trigger::text trigger,s.time_zone,"
          + "c.owner_user_id,s.agent_id,s.target_kind,s.thread_id,s.folder_id,s.environment_id,"
          + "s.workspace_mode,s.cwd,"
          + "s.version,w.available_at next_due_at";

  private static final String SCHEDULE_FROM =
      " from schedule s join schedule_creation c on c.schedule_id=s.id "
          + "left join space_folder f on f.id=s.folder_id "
          + "left join space_session p on p.session_id=s.session_id left join "
          + DurableWorkQueries.DUE_VIEW
          + " w on w.target_kind='SCHEDULE' and w.target_id=s.id";

  private final JdbcClient jdbc;

  ChatSpaceScheduleRepository(JdbcClient jdbc) {
    this.jdbc = jdbc;
  }

  Optional<ScheduleDefinition> find(Long actor, Long scheduleId, boolean lock) {
    return jdbc.sql(
            "select "
                + SCHEDULE_COLUMNS
                + SCHEDULE_FROM
                + " where c.owner_user_id=:actor and s.id=:id"
                + (lock ? " for update of s" : ""))
        .param("actor", actor)
        .param("id", scheduleId)
        .query(this::mapSchedule)
        .optional();
  }

  Optional<ScheduleDefinition> findById(Long scheduleId) {
    return jdbc.sql("select " + SCHEDULE_COLUMNS + SCHEDULE_FROM + " where s.id=:id")
        .param("id", scheduleId)
        .query(this::mapSchedule)
        .optional();
  }

  List<ScheduleDefinition> list(Long actor, @Nullable Long from, @Nullable Integer limit) {
    return jdbc.sql(
            "select "
                + SCHEDULE_COLUMNS
                + SCHEDULE_FROM
                + " where c.owner_user_id=:actor"
                + (from == null ? "" : " and s.id > :afterId")
                + " order by s.id limit :limit")
        .param("actor", actor)
        .param("afterId", from)
        .param("limit", limit)
        .query(this::mapSchedule)
        .list();
  }

  record Creation(Long scheduleId, String requestHash, boolean deleted) {}

  Optional<Creation> creation(Long actor, UUID key) {
    return jdbc.sql(
            "select c.schedule_id,c.request_hash,s.id is null as deleted from schedule_creation c "
                + "left join schedule s on s.id=c.schedule_id where c.owner_user_id=:actor and c.request_key=:key")
        .param("actor", actor)
        .param("key", key)
        .query(Creation.class)
        .optional();
  }

  boolean reserve(Long actor, UUID key, Long id, String hash) {
    return jdbc.sql(
                "insert into schedule_creation(owner_user_id,request_key,schedule_id,request_hash)"
                    + " values(:actor,:key,:id,:hash) on conflict (owner_user_id,request_key) do nothing")
            .param("actor", actor)
            .param("key", key)
            .param("id", id)
            .param("hash", hash)
            .update()
        == 1;
  }

  void insert(ScheduleDefinition schedule, @Nullable Long sessionId) {
    jdbc.sql(
            "insert into schedule(id,root_space_id,title,message,enabled,trigger,time_zone,"
                + "version,target_kind,agent_id,session_id,thread_id,folder_id,environment_id,"
                + "workspace_mode,cwd)"
                + " values(:id,:space,:title,:message,:enabled,cast(:trigger as jsonb),:zone,1,"
                + ":type,:agent,:session,:thread,:group,:environment,:workspaceMode,:cwd)")
        .param("id", schedule.id())
        .param(
            "space",
            schedule.target().groupId() == null && schedule.target().threadId() == null
                ? schedule.chatSpaceId()
                : null)
        .param("title", schedule.title())
        .param("message", schedule.message())
        .param("enabled", schedule.enabled())
        .param("trigger", StrictJson.standard().write(schedule.trigger(), "schedule trigger"))
        .param("zone", schedule.timeZone())
        .param("agent", schedule.agentId())
        .param("session", sessionId)
        .param("thread", schedule.target().threadId())
        .param("type", schedule.target().type().name())
        .param("group", schedule.target().groupId())
        .param("environment", schedule.target().environmentId())
        .param("workspaceMode", modeName(schedule.target().workspaceMode()))
        .param("cwd", schedule.target().cwd())
        .update();
  }

  void update(ScheduleDefinition schedule, @Nullable Long sessionId) {
    int updated =
        jdbc.sql(
                "update schedule set updated_at = current_timestamp, title=:title,message=:message,enabled=:enabled,"
                    + "trigger=cast(:trigger as jsonb),time_zone=:zone,agent_id=:agent,session_id=:session,thread_id=:thread,"
                    + "root_space_id=:space,target_kind=:type,folder_id=:group,environment_id=:environment,"
                    + "workspace_mode=:workspaceMode,cwd=:cwd,"
                    + "version=version+1 where id=:id and version=:previous")
            .param("title", schedule.title())
            .param("message", schedule.message())
            .param("enabled", schedule.enabled())
            .param("trigger", StrictJson.standard().write(schedule.trigger(), "schedule trigger"))
            .param("zone", schedule.timeZone())
            .param("agent", schedule.agentId())
            .param("session", sessionId)
            .param("thread", schedule.target().threadId())
            .param("type", schedule.target().type().name())
            .param("group", schedule.target().groupId())
            .param("environment", schedule.target().environmentId())
            .param("workspaceMode", modeName(schedule.target().workspaceMode()))
            .param("cwd", schedule.target().cwd())
            .param(
                "space",
                schedule.target().groupId() == null && schedule.target().threadId() == null
                    ? schedule.chatSpaceId()
                    : null)
            .param("id", schedule.id())
            .param("previous", schedule.version() - 1)
            .update();
    if (updated != 1) {
      throw new IllegalStateException("schedule update lost its locked row");
    }
  }

  void pause(ScheduleDefinition schedule) {
    int updated =
        jdbc.sql(
                "update schedule set updated_at = current_timestamp, enabled=false,version=version+1"
                    + " where id=:id and version=:previous")
            .param("id", schedule.id())
            .param("previous", schedule.version())
            .update();
    if (updated != 1) {
      throw new IllegalStateException("schedule pause lost its locked row");
    }
  }

  void delete(Long id) {
    if (jdbc.sql("delete from schedule where id=:id").param("id", id).update() != 1) {
      throw new IllegalStateException("schedule deletion lost its locked row");
    }
  }

  Instant now() {
    return jdbc.sql("select date_trunc('milliseconds',statement_timestamp())")
        .query(OffsetDateTime.class)
        .single()
        .toInstant();
  }

  Optional<ScheduleRun> findRun(Long scheduleId, String key) {
    return jdbc.sql(
            "select id,scheduled_at,started_at,c.owner_user_id as actor_user_id,outcome,reason,output_thread_id"
                + " from schedule_run r join schedule_creation c using(schedule_id) where schedule_id=:schedule and occurrence_key=:key")
        .param("schedule", scheduleId)
        .param("key", key)
        .query(this::mapRun)
        .optional();
  }

  ScheduleRunPage history(Long scheduleId, @Nullable Long from, int limit) {
    var rows =
        jdbc.sql(
                "select id,scheduled_at,started_at,c.owner_user_id as actor_user_id,outcome,reason,output_thread_id"
                    + " from schedule_run r join schedule_creation c using(schedule_id) where schedule_id=:schedule"
                    + (from == null ? "" : " and id<:fromId")
                    + " order by id desc limit :limit")
            .param("schedule", scheduleId)
            .param("fromId", from)
            .param("limit", limit + 1)
            .query(this::mapRun)
            .list();
    return rows.size() <= limit
        ? new ScheduleRunPage(rows, null)
        : new ScheduleRunPage(rows.subList(0, limit), rows.get(limit - 1).id().toString());
  }

  ScheduleRunPage runs(Long scheduleId, String before) {
    Instant cursorAt = null;
    Long cursorId = null;
    if (before != null) {
      try {
        String decoded = new String(Base64.getUrlDecoder().decode(before), StandardCharsets.UTF_8);
        String[] parts = decoded.split("\\|", -1);
        if (parts.length != 3 || !scheduleId.toString().equals(parts[0])) {
          throw new IllegalArgumentException();
        }
        cursorAt = Instant.ofEpochMilli(Long.parseLong(parts[1]));
        cursorId = DecimalLongs.parsePositive(parts[2], "cursor");
      } catch (IllegalArgumentException error) {
        throw DomainException.validationReason("INVALID_ARGUMENT", "Invalid schedule run cursor");
      }
    }
    List<ScheduleRun> rows =
        jdbc.sql(
                "select id,scheduled_at,started_at,c.owner_user_id as actor_user_id,outcome,reason,output_thread_id"
                    + " from schedule_run r join schedule_creation c using(schedule_id) where schedule_id=:schedule"
                    + " and (cast(:at as timestamptz) is null or (scheduled_at,id)<(cast(:at as timestamptz),:id))"
                    + " order by scheduled_at desc,id desc limit 6")
            .param("schedule", scheduleId)
            .param("at", offset(cursorAt))
            .param("id", cursorId)
            .query(this::mapRun)
            .list();
    boolean more = rows.size() > 5;
    if (more) {
      rows = rows.subList(0, 5);
    }
    String next = null;
    if (more && !rows.isEmpty()) {
      ScheduleRun last = rows.getLast();
      next =
          Base64.getUrlEncoder()
              .withoutPadding()
              .encodeToString(
                  (scheduleId + "|" + last.scheduledAt().toEpochMilli() + "|" + last.id())
                      .getBytes(StandardCharsets.UTF_8));
    }
    return new ScheduleRunPage(rows, next);
  }

  /**
   * Records a run and keeps only the most recently written {@value #RETAINED_RUNS} per schedule.
   */
  void insertRun(Long scheduleId, String occurrence, ScheduleRun run) {
    jdbc.sql(
            "insert into schedule_run(id,schedule_id,occurrence_key,scheduled_at,"
                + "started_at,outcome,reason,output_thread_id,created_at)"
                + " values(:id,:schedule,:key,:scheduled,:started,:outcome,:reason,:output,statement_timestamp())")
        .param("id", run.id())
        .param("schedule", scheduleId)
        .param("key", occurrence)
        .param("scheduled", offset(run.scheduledAt()))
        .param("started", offset(run.startedAt()))
        .param("outcome", run.outcome().name())
        .param("reason", run.reason())
        .param("output", run.outputThreadId())
        .update();
    jdbc.sql(
            "delete from schedule_run where id in (select id from schedule_run"
                + " where schedule_id=:schedule and id<>:id order by created_at desc,id desc offset :others)")
        .param("schedule", scheduleId)
        .param("id", run.id())
        .param("others", RETAINED_RUNS - 1)
        .update();
  }

  private ScheduleDefinition mapSchedule(ResultSet result, int row) throws SQLException {
    return new ScheduleDefinition(
        result.getObject("id", Long.class),
        result.getObject("space_id", Long.class),
        result.getString("title"),
        result.getString("message"),
        result.getBoolean("enabled"),
        StrictJson.standard()
            .read(result.getString("trigger"), ScheduleTrigger.class, "schedule trigger"),
        result.getString("time_zone"),
        result.getObject("owner_user_id", Long.class),
        result.getObject("agent_id", Long.class),
        new ScheduleTarget(
            ScheduleTargetType.valueOf(result.getString("target_kind")),
            result.getObject("thread_id", Long.class),
            result.getObject("folder_id", Long.class),
            result.getObject("environment_id", Long.class),
            result.getString("cwd"),
            mode(result.getString("workspace_mode"))),
        instant(result, "next_due_at"),
        result.getLong("version"));
  }

  private static WorkspaceMode mode(String value) {
    return value == null ? null : WorkspaceMode.valueOf(value);
  }

  private static String modeName(WorkspaceMode mode) {
    return mode == null ? null : mode.name();
  }

  private ScheduleRun mapRun(ResultSet result, int row) throws SQLException {
    return new ScheduleRun(
        result.getObject("id", Long.class),
        instant(result, "scheduled_at"),
        instant(result, "started_at"),
        result.getObject("actor_user_id", Long.class),
        ScheduleRunOutcome.valueOf(result.getString("outcome")),
        result.getString("reason"),
        result.getObject("output_thread_id", Long.class));
  }

  private static Instant instant(ResultSet result, String column) throws SQLException {
    OffsetDateTime value = result.getObject(column, OffsetDateTime.class);
    return value == null ? null : value.toInstant();
  }

  private static OffsetDateTime offset(Instant instant) {
    return instant == null ? null : instant.atOffset(ZoneOffset.UTC);
  }
}
