package fun.fengwk.kkstudio.chatspace;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceScheduleDTO;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceScheduleRunDTO;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceScheduleRunPageDTO;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceScheduleTargetDTO;
import fun.fengwk.kkstudio.chatspace.dto.ScheduleTriggerDTO;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.id.Uuids;
import fun.fengwk.kkstudio.common.json.StrictJson;
import fun.fengwk.kkstudio.work.DurableWorkQueries;

import java.nio.charset.StandardCharsets;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

@Repository
class ChatSpaceScheduleRepository {

  private static final int RETAINED_RUNS = 100;
  private static final String SCHEDULE_COLUMNS =
      "s.id,s.space_id,s.title,s.message,s.enabled,s.trigger::text trigger,s.time_zone,"
          + "s.owner_user_id,s.agent_id,s.target_kind,s.thread_id,s.group_id,s.environment_id,s.cwd,"
          + "s.version";

  private final JdbcClient jdbc;
  private final DurableWorkQueries workQueries;

  ChatSpaceScheduleRepository(JdbcClient jdbc) {
    this.jdbc = jdbc;
    this.workQueries = new DurableWorkQueries(jdbc);
  }

  Optional<ChatSpaceScheduleDTO> find(UUID spaceId, UUID scheduleId, boolean lock) {
    return jdbc.sql(
            "select "
                + SCHEDULE_COLUMNS
                + " from chat_space_schedule s where s.space_id=:space and s.id=:id"
                + (lock ? " for update of s" : ""))
        .param("space", spaceId)
        .param("id", scheduleId)
        .query(this::mapSchedule)
        .optional()
        .map(this::withNextDue);
  }

  Optional<ChatSpaceScheduleDTO> findById(UUID scheduleId) {
    return jdbc.sql("select " + SCHEDULE_COLUMNS + " from chat_space_schedule s where s.id=:id")
        .param("id", scheduleId)
        .query(this::mapSchedule)
        .optional()
        .map(this::withNextDue);
  }

  List<ChatSpaceScheduleDTO> list(UUID spaceId) {
    List<ChatSpaceScheduleDTO> schedules =
        jdbc.sql(
                "select "
                    + SCHEDULE_COLUMNS
                    + " from chat_space_schedule s where s.space_id=:space order by s.id")
            .param("space", spaceId)
            .query(this::mapSchedule)
            .list();
    Map<UUID, Instant> nextDues =
        workQueries.findAvailableAts(
            ChatSpaceScheduleRules.WORK_TYPE,
            schedules.stream().map(ChatSpaceScheduleDTO::id).toList());
    return schedules.stream()
        .map(schedule -> withNextDue(schedule, nextDues.get(schedule.id())))
        .toList();
  }

  private ChatSpaceScheduleDTO withNextDue(ChatSpaceScheduleDTO schedule) {
    Instant nextDue =
        workQueries
            .findAvailableAts(ChatSpaceScheduleRules.WORK_TYPE, List.of(schedule.id()))
            .get(schedule.id());
    return withNextDue(schedule, nextDue);
  }

  private static ChatSpaceScheduleDTO withNextDue(ChatSpaceScheduleDTO schedule, Instant nextDue) {
    return new ChatSpaceScheduleDTO(
        schedule.id(),
        schedule.chatSpaceId(),
        schedule.title(),
        schedule.message(),
        schedule.enabled(),
        schedule.trigger(),
        schedule.timeZone(),
        schedule.ownerUserId(),
        schedule.agentId(),
        schedule.target(),
        nextDue,
        schedule.version());
  }

  record Creation(UUID scheduleId, String requestHash, boolean deleted) {}

  Optional<Creation> creation(UUID actor, UUID spaceId, UUID key) {
    return jdbc.sql(
            "select schedule_id,request_hash,deleted_at is not null as deleted"
                + " from chat_space_schedule_creation where actor_user_id=:actor and space_id=:space and request_key=:key")
        .param("actor", actor)
        .param("space", spaceId)
        .param("key", key)
        .query(Creation.class)
        .optional();
  }

  boolean reserve(UUID actor, UUID spaceId, UUID key, UUID id, String hash) {
    return jdbc.sql(
                "insert into chat_space_schedule_creation(actor_user_id,space_id,request_key,schedule_id,request_hash)"
                    + " values(:actor,:space,:key,:id,:hash) on conflict (actor_user_id,space_id,request_key) do nothing")
            .param("actor", actor)
            .param("space", spaceId)
            .param("key", key)
            .param("id", id)
            .param("hash", hash)
            .update()
        == 1;
  }

  void insert(ChatSpaceScheduleDTO schedule, UUID sessionId) {
    jdbc.sql(
            "insert into chat_space_schedule(id,space_id,title,message,enabled,trigger,time_zone,"
                + "owner_user_id,version,target_kind,agent_id,session_id,thread_id,group_id,environment_id,cwd)"
                + " values(:id,:space,:title,:message,:enabled,cast(:trigger as jsonb),:zone,:owner,1,"
                + ":type,:agent,:session,:thread,:group,:environment,:cwd)")
        .param("id", schedule.id())
        .param("space", schedule.chatSpaceId())
        .param("title", schedule.title())
        .param("message", schedule.message())
        .param("enabled", schedule.enabled())
        .param("trigger", StrictJson.standard().write(schedule.trigger(), "schedule trigger"))
        .param("zone", schedule.timeZone())
        .param("owner", schedule.ownerUserId())
        .param("agent", schedule.agentId())
        .param("session", sessionId)
        .param("thread", schedule.target().threadId())
        .param("type", schedule.target().type().name())
        .param("group", schedule.target().groupId())
        .param("environment", schedule.target().environmentId())
        .param("cwd", schedule.target().cwd())
        .update();
  }

  void update(ChatSpaceScheduleDTO schedule, UUID sessionId) {
    int updated =
        jdbc.sql(
                "update chat_space_schedule set updated_at = current_timestamp, title=:title,message=:message,enabled=:enabled,"
                    + "trigger=cast(:trigger as jsonb),time_zone=:zone,agent_id=:agent,thread_id=:thread,"
                    + "session_id=:session,target_kind=:type,group_id=:group,environment_id=:environment,cwd=:cwd,"
                    + "version=version+1 where id=:id and version=:previous")
            .param("title", schedule.title())
            .param("message", schedule.message())
            .param("enabled", schedule.enabled())
            .param("trigger", StrictJson.standard().write(schedule.trigger(), "schedule trigger"))
            .param("zone", schedule.timeZone())
            .param("agent", schedule.agentId())
            .param("thread", schedule.target().threadId())
            .param("type", schedule.target().type().name())
            .param("group", schedule.target().groupId())
            .param("environment", schedule.target().environmentId())
            .param("cwd", schedule.target().cwd())
            .param("session", sessionId)
            .param("id", schedule.id())
            .param("previous", schedule.version() - 1)
            .update();
    if (updated != 1) {
      throw new IllegalStateException("schedule update lost its locked row");
    }
  }

  void pause(ChatSpaceScheduleDTO schedule) {
    int updated =
        jdbc.sql(
                "update chat_space_schedule set updated_at = current_timestamp, enabled=false,version=version+1"
                    + " where id=:id and version=:previous")
            .param("id", schedule.id())
            .param("previous", schedule.version())
            .update();
    if (updated != 1) {
      throw new IllegalStateException("schedule pause lost its locked row");
    }
  }

  void delete(UUID spaceId, UUID id) {
    int deleted =
        jdbc.sql("delete from chat_space_schedule where space_id=:space and id=:id")
            .param("space", spaceId)
            .param("id", id)
            .update();
    int marked =
        jdbc.sql(
                "update chat_space_schedule_creation set deleted_at=current_timestamp, updated_at=current_timestamp"
                    + " where space_id=:space and schedule_id=:id and deleted_at is null")
            .param("space", spaceId)
            .param("id", id)
            .update();
    if (deleted != 1 || marked != 1) {
      throw new IllegalStateException("schedule deletion lost its definition or creation record");
    }
  }

  /** A restored space only accepts occurrences after its most recent restoration. */
  boolean spaceAccepts(UUID spaceId, Instant occurrence, boolean lock) {
    return jdbc.sql(
            "select archived_at is null and (unarchived_at is null or unarchived_at < :tick)"
                + " from chat_space where id = :space"
                + (lock ? " for share" : ""))
        .param("space", spaceId)
        .param("tick", occurrence.atOffset(ZoneOffset.UTC))
        .query(Boolean.class)
        .optional()
        .orElse(false);
  }

  Instant now() {
    return jdbc.sql("select date_trunc('milliseconds',statement_timestamp())")
        .query(OffsetDateTime.class)
        .single()
        .toInstant();
  }

  Optional<ChatSpaceScheduleRunDTO> findRun(UUID scheduleId, String key) {
    return jdbc.sql(
            "select id,scheduled_at,started_at,actor_user_id,outcome,reason,output_thread_id"
                + " from chat_space_schedule_run where schedule_id=:schedule and occurrence_key=:key")
        .param("schedule", scheduleId)
        .param("key", key)
        .query(this::mapRun)
        .optional();
  }

  ChatSpaceScheduleRunPageDTO runs(UUID scheduleId, String before) {
    Instant cursorAt = null;
    UUID cursorId = null;
    if (before != null) {
      try {
        String decoded = new String(Base64.getUrlDecoder().decode(before), StandardCharsets.UTF_8);
        String[] parts = decoded.split("\\|", -1);
        if (parts.length != 3 || !scheduleId.toString().equals(parts[0])) {
          throw new IllegalArgumentException();
        }
        cursorAt = Instant.ofEpochMilli(Long.parseLong(parts[1]));
        cursorId = Uuids.parseCanonical(parts[2], "cursor");
      } catch (IllegalArgumentException error) {
        throw DomainException.validationReason("INVALID_ARGUMENT", "Invalid schedule run cursor");
      }
    }
    List<ChatSpaceScheduleRunDTO> rows =
        jdbc.sql(
                "select id,scheduled_at,started_at,actor_user_id,outcome,reason,output_thread_id"
                    + " from chat_space_schedule_run where schedule_id=:schedule"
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
      ChatSpaceScheduleRunDTO last = rows.getLast();
      next =
          Base64.getUrlEncoder()
              .withoutPadding()
              .encodeToString(
                  (scheduleId + "|" + last.scheduledAt().toEpochMilli() + "|" + last.id())
                      .getBytes(StandardCharsets.UTF_8));
    }
    return new ChatSpaceScheduleRunPageDTO(rows, next);
  }

  /**
   * Records a run and keeps only the most recently written {@value #RETAINED_RUNS} per schedule.
   */
  void insertRun(UUID scheduleId, String occurrence, ChatSpaceScheduleRunDTO run) {
    jdbc.sql(
            "insert into chat_space_schedule_run(id,schedule_id,actor_user_id,occurrence_key,scheduled_at,"
                + "started_at,outcome,reason,output_thread_id,created_at)"
                + " values(:id,:schedule,:actor,:key,:scheduled,:started,:outcome,:reason,:output,statement_timestamp())")
        .param("id", run.id())
        .param("schedule", scheduleId)
        .param("actor", run.actorUserId())
        .param("key", occurrence)
        .param("scheduled", offset(run.scheduledAt()))
        .param("started", offset(run.startedAt()))
        .param("outcome", run.result().name())
        .param("reason", run.reason())
        .param("output", run.outputThreadId())
        .update();
    jdbc.sql(
            "delete from chat_space_schedule_run where id in (select id from chat_space_schedule_run"
                + " where schedule_id=:schedule and id<>:id order by created_at desc,id desc offset :others)")
        .param("schedule", scheduleId)
        .param("id", run.id())
        .param("others", RETAINED_RUNS - 1)
        .update();
  }

  private ChatSpaceScheduleDTO mapSchedule(ResultSet result, int row) throws SQLException {
    return new ChatSpaceScheduleDTO(
        result.getObject("id", UUID.class),
        result.getObject("space_id", UUID.class),
        result.getString("title"),
        result.getString("message"),
        result.getBoolean("enabled"),
        StrictJson.standard()
            .read(result.getString("trigger"), ScheduleTriggerDTO.class, "schedule trigger"),
        result.getString("time_zone"),
        result.getObject("owner_user_id", UUID.class),
        result.getObject("agent_id", UUID.class),
        new ChatSpaceScheduleTargetDTO(
            ChatSpaceScheduleTargetDTO.Type.valueOf(result.getString("target_kind")),
            result.getObject("thread_id", UUID.class),
            result.getObject("group_id", UUID.class),
            result.getObject("environment_id", UUID.class),
            result.getString("cwd")),
        null,
        result.getLong("version"));
  }

  private ChatSpaceScheduleRunDTO mapRun(ResultSet result, int row) throws SQLException {
    return new ChatSpaceScheduleRunDTO(
        result.getObject("id", UUID.class),
        instant(result, "scheduled_at"),
        instant(result, "started_at"),
        result.getObject("actor_user_id", UUID.class),
        ChatSpaceScheduleRunDTO.Result.valueOf(result.getString("outcome")),
        result.getString("reason"),
        result.getObject("output_thread_id", UUID.class));
  }

  private static Instant instant(ResultSet result, String column) throws SQLException {
    OffsetDateTime value = result.getObject(column, OffsetDateTime.class);
    return value == null ? null : value.toInstant();
  }

  private static OffsetDateTime offset(Instant instant) {
    return instant == null ? null : instant.atOffset(ZoneOffset.UTC);
  }
}
