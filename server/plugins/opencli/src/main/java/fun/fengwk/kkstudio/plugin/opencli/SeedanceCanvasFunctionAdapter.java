package fun.fengwk.kkstudio.plugin.opencli;

import static fun.fengwk.kkstudio.canvas.function.CanvasArguments.extractText;

import lombok.extern.slf4j.Slf4j;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;

import fun.fengwk.kkstudio.canvas.function.CanvasFunctionAdapter;
import fun.fengwk.kkstudio.canvas.function.CanvasFunctionDefinition;
import fun.fengwk.kkstudio.canvas.function.CanvasFunctionExecutionContext;
import fun.fengwk.kkstudio.canvas.function.CanvasFunctionFrozenReference;
import fun.fengwk.kkstudio.canvas.function.CanvasFunctionFrozenRun;
import fun.fengwk.kkstudio.canvas.function.CanvasFunctionNotSubmittedException;
import fun.fengwk.kkstudio.canvas.function.CanvasFunctionReferencePolicy;
import fun.fengwk.kkstudio.canvas.function.CanvasFunctionUnknownException;
import fun.fengwk.kkstudio.canvas.function.CanvasJson;
import fun.fengwk.kkstudio.canvas.function.CanvasJson.JsonNumber;
import fun.fengwk.kkstudio.canvas.function.CanvasJson.JsonObject;
import fun.fengwk.kkstudio.canvas.function.CanvasResourceKind;
import fun.fengwk.kkstudio.platform.plugin.support.PluginHttpSupport;
import fun.fengwk.kkstudio.plugin.opencli.OpenCliHubClient.Execution;
import fun.fengwk.kkstudio.plugin.opencli.OpenCliHubClient.ExecutionResource;
import fun.fengwk.kkstudio.plugin.opencli.OpenCliHubClient.ExecutionStatus;
import fun.fengwk.kkstudio.plugin.opencli.OpenCliHubClient.HubResourceStream;

import java.io.IOException;
import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

/** 通过 OpenCLI Hub + jimeng-agent 执行 Seedance 2.0 系列。 */
@Slf4j
public class SeedanceCanvasFunctionAdapter implements CanvasFunctionAdapter {

  private static final Pattern ASSET_ID = Pattern.compile("[0-9a-f]{16}");
  private static final Set<String> FUNCTION_NAMES =
      Set.of("seedance2.0", "seedance2.0fast", "seedance2.0_vip", "seedance2.0fast_vip");
  private static final String UNKNOWN_SUBMISSION =
      "Seedance submission outcome unknown; automatic resubmission is forbidden";
  private static final String UNKNOWN_STATUS =
      "Seedance asset result could not be recovered; resume to query the original asset";
  private static final String CARD_PENDING =
      "Seedance generation is waiting for credit confirmation in Jimeng; confirm the credits in Jimeng and resume this run";
  private static final String NOT_CREATED_REASON = "Seedance generation was not created";
  private static final String NEVER_STARTED_CODE = "HUB_NEVER_STARTED";
  private static final String PREPARATION_FAILED = "PREPARATION_FAILED";
  private static final List<String> NOT_CREATED_PREFIXES =
      List.of("JIMENG_PREPARE_FAILED", "JIMENG_SUBMIT_FAILED", "JIMENG_SUBMIT_REJECTED");
  private static final String UNCONFIRMED_PREFIX = "JIMENG_SUBMIT_UNCONFIRMED";
  private static final String STATUS_WAITING = "SEEDANCE_STATUS_WAITING";

  private static final JsonObject ARGS_SCHEMA =
      CanvasJson.parseObject(
          """
          {
            "type": "object",
            "description": "Seedance parameters",
            "additionalProperties": false,
            "properties": {
              "prompt": {
                "type": "string",
                "description": "Prompt text"
              },
              "ratio": {
                "type": "string",
                "description": "Aspect ratio",
                "enum": ["1:1", "3:4", "16:9", "4:3", "9:16", "21:9"],
                "default": "16:9"
              },
              "duration": {
                "type": "integer",
                "description": "Duration in seconds",
                "minimum": 4,
                "maximum": 15,
                "default": 5
              },
              "references": {
                "type": "array",
                "description": "Reference resources",
                "items": {
                  "type": "resourceReference",
                  "description": "Reference resource"
                },
                "minItems": 0,
                "maxItems": 12
              }
            },
            "required": ["prompt"]
          }
          """);

  private static final CanvasFunctionReferencePolicy REFERENCE_POLICY =
      new CanvasFunctionReferencePolicy(
          Set.of(CanvasResourceKind.IMAGE, CanvasResourceKind.VIDEO, CanvasResourceKind.AUDIO),
          12,
          Map.of(CanvasResourceKind.VIDEO, 3, CanvasResourceKind.AUDIO, 3));

  private static final List<CanvasFunctionDefinition> DEFINITIONS =
      List.of(
          definition("seedance2.0", "Seedance 2.0"),
          definition("seedance2.0fast", "Seedance 2.0 Fast"),
          definition("seedance2.0_vip", "Seedance 2.0 VIP"),
          definition("seedance2.0fast_vip", "Seedance 2.0 Fast VIP"));

  private final OpenCliSettings settings;
  private final URI hubOrigin;
  private final OpenCliHubClient client;
  private final OpenCliReferenceUploader uploader;
  private final ObjectMapper mapper;
  private final Clock clock;
  private final Sleeper sleeper;

  public SeedanceCanvasFunctionAdapter(OpenCliSettings settings, OpenCliHubClient client) {
    this(settings, client, JsonMapper.builder().build(), Clock.systemUTC(), Thread::sleep);
  }

  SeedanceCanvasFunctionAdapter(
      OpenCliSettings settings,
      OpenCliHubClient client,
      ObjectMapper objectMapper,
      Sleeper sleeper) {
    this(settings, client, objectMapper, Clock.systemUTC(), sleeper);
  }

  SeedanceCanvasFunctionAdapter(
      OpenCliSettings settings,
      OpenCliHubClient client,
      ObjectMapper objectMapper,
      Clock clock,
      Sleeper sleeper) {
    this.settings = Objects.requireNonNull(settings, "settings");
    this.hubOrigin = OpenCliHubTransport.configuredOrigin(settings);
    this.client = Objects.requireNonNull(client, "client");
    uploader = new OpenCliReferenceUploader(client);
    mapper = PluginHttpSupport.strictJson(objectMapper);
    this.clock = Objects.requireNonNull(clock, "clock");
    this.sleeper = Objects.requireNonNull(sleeper, "sleeper");
  }

  @Override
  public List<CanvasFunctionDefinition> functions() {
    return DEFINITIONS;
  }

  @Override
  public boolean enabled() {
    return settings.enabled()
        && settings.seedance().enabled()
        && settings.seedance().workspaceId() != null;
  }

  @Override
  public String unavailableReason() {
    return enabled() ? null : "Seedance generation is disabled";
  }

  private Duration seedanceHubExecutionTimeout() {
    return Duration.ofMillis(settings.seedance().hubExecutionTimeoutMillis());
  }

  @Override
  public void preflight(CanvasFunctionFrozenRun run) {
    if (!FUNCTION_NAMES.contains(run.definition().name())) {
      throw new IllegalArgumentException(
          "unsupported Seedance function: " + run.definition().name());
    }
    String prompt = extractText(run.args(), "prompt");
    if (prompt == null || prompt.isBlank()) {
      throw new IllegalArgumentException("Seedance prompt must not be blank");
    }
    if (run.manifest().size() > 12) {
      throw new IllegalArgumentException("Seedance accepts at most 12 references");
    }
    long videoDuration = 0L;
    long audioDuration = 0L;
    int videoCount = 0;
    int audioCount = 0;
    for (CanvasFunctionFrozenReference reference : run.manifest()) {
      switch (reference.kind()) {
        case IMAGE -> {
          if (!reference.mediaType().toLowerCase(Locale.ROOT).startsWith("image/")) {
            throw new IllegalArgumentException("Seedance IMAGE reference must use image/* MIME");
          }
        }
        case VIDEO -> {
          videoCount++;
          MediaMetadata metadata = parseMetadata(reference, true);
          if (!Set.of("mp4", "mov").contains(metadata.container())) {
            throw new IllegalArgumentException("Seedance VIDEO requires MP4/MOV container");
          }
          validateDuration(metadata.durationMs(), "VIDEO");
          videoDuration += metadata.durationMs();
        }
        case AUDIO -> {
          audioCount++;
          MediaMetadata metadata = parseMetadata(reference, false);
          if (!Set.of("wav", "mp3").contains(metadata.container())) {
            throw new IllegalArgumentException("Seedance AUDIO container is invalid");
          }
          validateDuration(metadata.durationMs(), "AUDIO");
          audioDuration += metadata.durationMs();
        }
        case TEXT -> throw new IllegalArgumentException("Seedance does not accept TEXT references");
      }
    }
    if (videoCount > 3 || audioCount > 3) {
      throw new IllegalArgumentException("Seedance accepts at most 3 VIDEO and 3 AUDIO references");
    }
    if (videoDuration > 15_000L) {
      throw new IllegalArgumentException(
          "Seedance VIDEO total duration must be at most 15 seconds");
    }
    if (audioDuration > 15_000L) {
      throw new IllegalArgumentException(
          "Seedance AUDIO total duration must be at most 15 seconds");
    }
  }

  @Override
  public void submit(CanvasFunctionExecutionContext context, CanvasFunctionFrozenRun run) {
    preflight(run);
    Map<String, Object> state = OpenCliAdapterState.copy(run.adapterState());
    OpenCliAdapterState.bindSubmission(state, hubOrigin);
    List<String> argv;
    try {
      OpenCliReferenceUploader.UploadResult uploadResult = uploader.uploadAll(context, run, state);
      List<OpenCliAdapterState.UploadedInput> uploads = uploadResult.uploads();
      state = uploadResult.state();
      String assetId = newAssetId();
      state.put(OpenCliAdapterState.ASSET_ID, assetId);
      context.checkpoint("SEEDANCE_SUBMITTING", state);
      argv = buildSubmitArgv(run, uploads, assetId);
    } catch (RuntimeException failure) {
      if (!context.isRunning() || failure instanceof CanvasFunctionUnknownException) {
        throw failure;
      }
      log.warn(
          "Seedance preparation before submission failed type={}",
          failure.getClass().getSimpleName());
      throw new CanvasFunctionNotSubmittedException(NOT_CREATED_REASON + ": " + PREPARATION_FAILED);
    }
    Execution submitted;
    try {
      submitted = client.execute(argv, settings.seedance().hubExecutionTimeoutMillis());
    } catch (RuntimeException failure) {
      if (!context.isRunning()) {
        throw failure;
      }
      if (failure instanceof OpenCliHubException hubFailure
          && OpenCliAdapterState.provesSubmitNotCreated(hubFailure)) {
        log.warn("Seedance submission rejected before creation kind={}", hubFailure.kind());
        throw new CanvasFunctionNotSubmittedException(
            NOT_CREATED_REASON + ": " + hubFailure.kind().name());
      }
      // 其余失败可能发生在 Hub 已受理后；只按 type 记录，不把原始 message/cause 交给人工决议。
      log.warn("Seedance submission outcome unknown type={}", failure.getClass().getSimpleName());
      throw new CanvasFunctionUnknownException(UNKNOWN_SUBMISSION);
    }
    String executionId = submitted.id();
    state.put(OpenCliAdapterState.EXECUTION_ID, executionId);
    context.checkpoint("SEEDANCE_SUBMISSION_POLLING", state);
    confirmSubmission(context, executionId, state);
  }

  private void confirmSubmission(
      CanvasFunctionExecutionContext context, String executionId, Map<String, Object> state) {
    Execution submission;
    try {
      submission = awaitHubExecution(context, executionId, seedanceHubExecutionTimeout());
    } catch (RuntimeException failure) {
      if (!context.isRunning()) {
        throw failure;
      }
      log.warn(
          "Seedance submission polling outcome unknown type={}",
          failure.getClass().getSimpleName());
      throw new CanvasFunctionUnknownException(UNKNOWN_SUBMISSION);
    }
    rejectDefinitelyNotCreated(submission);
    JsonNode row =
        submission.status() == ExecutionStatus.SUCCEEDED && submission.started()
            ? singleResultRow(submission.stdout())
            : null;
    if (!submittedRow(row)) {
      throw new CanvasFunctionUnknownException(UNKNOWN_SUBMISSION);
    }
    state.remove(OpenCliAdapterState.EXECUTION_ID);
    state.put(OpenCliAdapterState.POLL_STARTED_AT, clock.instant().toString());
    context.checkpoint(STATUS_WAITING, state);
  }

  private static boolean submittedRow(JsonNode row) {
    JsonNode submitted = row == null ? null : row.get("submitted");
    return submitted != null && submitted.isBoolean() && submitted.booleanValue();
  }

  /** 只有可证明未创建外部任务的终态才能抛出 NotSubmitted；原因只保留固定文案与错误码。 */
  private void rejectDefinitelyNotCreated(Execution execution) {
    if (!execution.status().terminal() || execution.status() == ExecutionStatus.SUCCEEDED) {
      return;
    }
    String prefix = failurePrefix(execution.stdout());
    if (UNCONFIRMED_PREFIX.equals(prefix)) {
      return;
    }
    if (!execution.started()) {
      throw new CanvasFunctionNotSubmittedException(NOT_CREATED_REASON + ": " + NEVER_STARTED_CODE);
    }
    if (prefix != null) {
      throw new CanvasFunctionNotSubmittedException(NOT_CREATED_REASON + ": " + prefix);
    }
  }

  private String failurePrefix(String stdout) {
    if (stdout == null || stdout.isBlank()) {
      return null;
    }
    JsonNode root;
    try {
      root = mapper.readTree(stdout);
    } catch (JacksonException exception) {
      log.warn(
          "Seedance failure stdout is not valid JSON type={}",
          exception.getClass().getSimpleName());
      return null;
    }
    if (root == null || !root.isObject()) {
      return null;
    }
    JsonNode ok = root.get("ok");
    if (ok == null || !ok.isBoolean() || ok.booleanValue()) {
      return null;
    }
    JsonNode error = root.get("error");
    if (error == null || !error.isObject()) {
      return null;
    }
    JsonNode message = error.get("message");
    if (message == null || !message.isTextual()) {
      return null;
    }
    String text = message.textValue().stripLeading();
    for (String prefix : NOT_CREATED_PREFIXES) {
      if (hasCodePrefix(text, prefix)) {
        return prefix;
      }
    }
    return hasCodePrefix(text, UNCONFIRMED_PREFIX) ? UNCONFIRMED_PREFIX : null;
  }

  private static boolean hasCodePrefix(String text, String code) {
    if (!text.startsWith(code)) {
      return false;
    }
    if (text.length() == code.length()) {
      return true;
    }
    char next = text.charAt(code.length());
    return next == ':' || Character.isWhitespace(next);
  }

  @Override
  public List<UUID> execute(CanvasFunctionExecutionContext context, CanvasFunctionFrozenRun run) {
    OpenCliAdapterState.requireOrigin(run.adapterState(), hubOrigin);
    preflight(run);
    Map<String, Object> state = OpenCliAdapterState.copy(run.adapterState());
    String assetId = OpenCliAdapterState.optionalString(state, OpenCliAdapterState.ASSET_ID);
    if (assetId == null) {
      throw new CanvasFunctionUnknownException(UNKNOWN_SUBMISSION);
    }
    if ("SUBMITTED".equals(run.stage())) {
      String submissionExecutionId =
          OpenCliAdapterState.optionalString(state, OpenCliAdapterState.EXECUTION_ID);
      if (submissionExecutionId != null && optionalPollStartedAt(state) == null) {
        // 人工恢复未确认提交：只检查原提交是否可证明未创建，随后一律按资产编号查询。
        inspectResumedSubmission(context, submissionExecutionId);
        state.remove(OpenCliAdapterState.EXECUTION_ID);
      }
      state.put(OpenCliAdapterState.POLL_STARTED_AT, clock.instant().toString());
      context.checkpoint(STATUS_WAITING, state);
    }

    Instant deadline = pollDeadline(state);
    while (true) {
      requireRunning(context);
      Duration remaining = remainingPollTime(deadline);
      String executionId =
          OpenCliAdapterState.optionalString(state, OpenCliAdapterState.EXECUTION_ID);
      if (executionId == null) {
        long waitMillis =
            Math.min(settings.seedance().statusPollIntervalMillis(), remaining.toMillis());
        try {
          sleep(Duration.ofMillis(waitMillis));
        } catch (RuntimeException failure) {
          throw unknownStatus(context, failure);
        }
        requireRunning(context);
      }
      Instant queryDeadline = clock.instant().plus(seedanceHubExecutionTimeout());
      if (deadline.isBefore(queryDeadline)) {
        queryDeadline = deadline;
      }
      Execution statusResult = null;
      if (executionId == null) {
        long timeoutMillis = Math.max(1, remainingPollTime(queryDeadline).toMillis());
        try {
          statusResult = client.execute(buildStatusArgv(assetId), timeoutMillis);
        } catch (RuntimeException failure) {
          throw unknownStatus(context, failure);
        }
        executionId = statusResult.id();
        state.put(OpenCliAdapterState.EXECUTION_ID, executionId);
        context.checkpoint("SEEDANCE_STATUS_POLLING", state);
      }
      if (statusResult == null || !statusResult.status().terminal()) {
        Duration queryRemaining = remainingPollTime(queryDeadline);
        try {
          statusResult = awaitHubExecution(context, executionId, queryRemaining);
        } catch (RuntimeException failure) {
          // 没看到终态，保留查询 ID 供 RESUME 继续查。
          throw unknownStatus(context, failure);
        }
      }
      state.remove(OpenCliAdapterState.EXECUTION_ID);
      JsonNode row =
          statusResult.status() == ExecutionStatus.SUCCEEDED
                  && statusResult.started()
                  && clock.instant().isBefore(queryDeadline)
              ? singleResultRow(statusResult.stdout())
              : null;
      String status = statusText(row);
      if ("failed".equals(status) || "cancelled".equals(status)) {
        context.checkpoint(STATUS_WAITING, state);
        throw new OpenCliHubException("Seedance asset ended as " + status);
      }
      if ("ready".equals(status)) {
        context.checkpoint("SEEDANCE_MATERIALIZING", state);
        return materializeReady(context, run, row, statusResult.resources());
      }
      context.checkpoint(STATUS_WAITING, state);
      if ("card_pending".equals(status)) {
        throw new CanvasFunctionUnknownException(CARD_PENDING);
      }
      if (!"generating".equals(status)
          && !"not_found".equals(status)
          && !"unknown".equals(status)) {
        throw new CanvasFunctionUnknownException(UNKNOWN_STATUS);
      }
    }
  }

  private void inspectResumedSubmission(
      CanvasFunctionExecutionContext context, String submissionExecutionId) {
    Execution execution;
    try {
      execution = client.getExecution(submissionExecutionId, 0);
    } catch (RuntimeException failure) {
      if (!context.isRunning()) {
        throw failure;
      }
      log.warn(
          "Seedance resumed submission inspection failed type={}",
          failure.getClass().getSimpleName());
      return;
    }
    rejectDefinitelyNotCreated(execution);
  }

  private static String optionalPollStartedAt(Map<String, Object> state) {
    return OpenCliAdapterState.optionalString(state, OpenCliAdapterState.POLL_STARTED_AT);
  }

  private static String newAssetId() {
    String assetId = UUID.randomUUID().toString().replace("-", "").substring(0, 16);
    if (!ASSET_ID.matcher(assetId).matches()) {
      throw new IllegalStateException("generated Seedance asset id is invalid");
    }
    return assetId;
  }

  private List<UUID> materializeReady(
      CanvasFunctionExecutionContext context,
      CanvasFunctionFrozenRun run,
      JsonNode row,
      List<ExecutionResource> resources) {
    JsonNode downloaded = row.path("downloaded");
    if (!downloaded.isBoolean()
        || !downloaded.booleanValue()
        || resources.size() != 1
        || !resources.get(0).mimeType().toLowerCase(Locale.ROOT).startsWith("video/")) {
      throw new CanvasFunctionUnknownException(UNKNOWN_STATUS);
    }
    try (HubResourceStream stream = client.openResource(resources.get(0))) {
      return List.of(context.materializeOutput(run.output(0), stream.content()));
    } catch (RuntimeException failure) {
      throw unknownStatus(context, failure);
    } catch (IOException failure) {
      log.warn("Seedance Hub resource close failed type={}", failure.getClass().getSimpleName());
      throw new CanvasFunctionUnknownException(UNKNOWN_STATUS);
    }
  }

  private static RuntimeException unknownStatus(
      CanvasFunctionExecutionContext context, RuntimeException failure) {
    if (!context.isRunning()) {
      return failure;
    }
    log.warn("Seedance asset recovery failed type={}", failure.getClass().getSimpleName());
    return new CanvasFunctionUnknownException(UNKNOWN_STATUS);
  }

  private static String statusText(JsonNode row) {
    JsonNode status = row == null ? null : row.get("status");
    return status != null && status.isTextual() ? status.textValue() : null;
  }

  private static void requireRunning(CanvasFunctionExecutionContext context) {
    if (!context.isRunning()) {
      throw new IllegalStateException("Canvas Function run is no longer running");
    }
  }

  private Duration remainingPollTime(Instant deadline) {
    Duration remaining = Duration.between(clock.instant(), deadline);
    if (remaining.isNegative() || remaining.isZero()) {
      throw new CanvasFunctionUnknownException(UNKNOWN_STATUS);
    }
    return remaining;
  }

  @Override
  public void cancel(CanvasFunctionFrozenRun run) {
    if (!OpenCliAdapterState.matchesOrigin(run.adapterState(), hubOrigin)) {
      return;
    }
    String executionId =
        OpenCliAdapterState.optionalString(run.adapterState(), OpenCliAdapterState.EXECUTION_ID);
    if (executionId != null) {
      client.cancelPendingBestEffort(executionId);
    }
  }

  private List<String> buildSubmitArgv(
      CanvasFunctionFrozenRun run,
      List<OpenCliAdapterState.UploadedInput> uploads,
      String assetId) {
    OpenCliAdapterState.requireCompleteUploads(run, uploads);
    String ratio = extractText(run.args(), "ratio", "16:9");
    int duration = extractInt(run.args(), "duration", 5);
    String prompt = extractText(run.args(), "prompt");
    List<String> argv = new ArrayList<>();
    argv.addAll(
        List.of(
            "jimeng-agent",
            "video",
            "--workspace",
            settings.seedance().workspaceId(),
            "--ratio",
            ratio,
            "--model-version",
            run.definition().name(),
            "--duration",
            Integer.toString(duration),
            "--asset-id",
            assetId));
    for (int index = 0; index < run.manifest().size(); index++) {
      argv.add(referenceFlag(run.manifest().get(index).kind()));
      argv.add(uploads.get(index).resourcePath());
    }
    argv.add("--prompt");
    argv.add(prompt);
    argv.add("--submit");
    argv.add("1");
    argv.add("--retry");
    argv.add(Integer.toString(settings.seedance().retry()));
    Integer maxCredits = settings.seedance().maxCredits();
    if (maxCredits != null) {
      argv.add("--max-credits");
      argv.add(Integer.toString(maxCredits));
    }
    return List.copyOf(argv);
  }

  private List<String> buildStatusArgv(String assetId) {
    return List.of(
        "jimeng-agent",
        "status",
        "--workspace",
        settings.seedance().workspaceId(),
        "--search-key",
        assetId,
        "--download",
        "1",
        "--type",
        "video",
        "--limit",
        "1",
        "--max-pages",
        "5");
  }

  private Execution awaitHubExecution(
      CanvasFunctionExecutionContext context, String executionId, Duration maxWait) {
    return OpenCliAdapterState.awaitTerminal(client, context, executionId, maxWait, "Seedance");
  }

  /** CLI 结果行固定为单元素数组；其他形状一律视为不可信响应。 */
  private JsonNode singleResultRow(String stdout) {
    if (stdout == null || stdout.isBlank()) {
      return null;
    }
    try {
      JsonNode root = mapper.readTree(stdout);
      if (root instanceof ArrayNode array && array.size() == 1 && array.get(0).isObject()) {
        return array.get(0);
      }
      return null;
    } catch (JacksonException exception) {
      log.warn("Seedance stdout is not valid JSON type={}", exception.getClass().getSimpleName());
      return null;
    }
  }

  private MediaMetadata parseMetadata(CanvasFunctionFrozenReference reference, boolean video) {
    String container;
    if (video) {
      container =
          switch (reference.mediaType().toLowerCase(Locale.ROOT)) {
            case "video/mp4" -> "mp4";
            case "video/quicktime" -> "mov";
            default -> throw new IllegalArgumentException(
                "Seedance VIDEO requires video/mp4 or video/quicktime, got "
                    + reference.mediaType());
          };
    } else {
      container =
          switch (reference.mediaType().toLowerCase(Locale.ROOT)) {
            case "audio/wav" -> "wav";
            case "audio/mpeg" -> "mp3";
            default -> throw new IllegalArgumentException(
                "Seedance AUDIO requires audio/wav or audio/mpeg, got " + reference.mediaType());
          };
    }
    Long durationMs = reference.durationMs();
    if (durationMs == null || durationMs <= 0L) {
      throw new IllegalArgumentException("Seedance media reference must carry durationMs");
    }
    return new MediaMetadata(container, durationMs);
  }

  private Instant pollDeadline(Map<String, Object> state) {
    String started = OpenCliAdapterState.optionalString(state, OpenCliAdapterState.POLL_STARTED_AT);
    if (started == null) {
      throw new CanvasFunctionUnknownException(UNKNOWN_STATUS);
    }
    try {
      return Instant.parse(started).plus(settings.seedance().maxWaitMillis(), ChronoUnit.MILLIS);
    } catch (DateTimeParseException exception) {
      throw new CanvasFunctionUnknownException(UNKNOWN_STATUS);
    }
  }

  private void sleep(Duration interval) {
    try {
      sleeper.sleep(interval.toMillis());
    } catch (InterruptedException exception) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("Seedance polling interrupted", exception);
    }
  }

  private static String referenceFlag(CanvasResourceKind kind) {
    return switch (kind) {
      case IMAGE -> "--image";
      case VIDEO -> "--video";
      case AUDIO -> "--audio";
      case TEXT -> throw new IllegalArgumentException("TEXT cannot be a Seedance reference");
    };
  }

  private static void validateDuration(long durationMs, String kind) {
    if (durationMs < 2000L || durationMs > 15_000L) {
      throw new IllegalArgumentException(kind + " duration must be between 2 and 15 seconds");
    }
  }

  private static CanvasFunctionDefinition definition(String key, String label) {
    return CanvasFunctionDefinition.of(
        key, label, ARGS_SCHEMA, CanvasResourceKind.VIDEO, REFERENCE_POLICY);
  }

  private static int extractInt(JsonObject args, String field, int defaultValue) {
    CanvasJson json = args.values().get(field);
    if (json instanceof JsonNumber number) {
      return number.value().intValueExact();
    }
    if (json == null) {
      return defaultValue;
    }
    throw new IllegalArgumentException(field + " must be an integer");
  }

  private record MediaMetadata(String container, long durationMs) {}

  @FunctionalInterface
  interface Sleeper {
    void sleep(long millis) throws InterruptedException;
  }
}
