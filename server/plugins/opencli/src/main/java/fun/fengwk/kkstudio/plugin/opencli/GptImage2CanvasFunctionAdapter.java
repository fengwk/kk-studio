package fun.fengwk.kkstudio.plugin.opencli;

import static fun.fengwk.kkstudio.canvas.function.CanvasArguments.extractText;

import fun.fengwk.kkstudio.canvas.function.CanvasFunctionAdapter;
import fun.fengwk.kkstudio.canvas.function.CanvasFunctionDefinition;
import fun.fengwk.kkstudio.canvas.function.CanvasFunctionExecutionContext;
import fun.fengwk.kkstudio.canvas.function.CanvasFunctionFailedException;
import fun.fengwk.kkstudio.canvas.function.CanvasFunctionFrozenReference;
import fun.fengwk.kkstudio.canvas.function.CanvasFunctionFrozenRun;
import fun.fengwk.kkstudio.canvas.function.CanvasFunctionReferencePolicy;
import fun.fengwk.kkstudio.canvas.function.CanvasFunctionSubmission;
import fun.fengwk.kkstudio.canvas.function.CanvasJson;
import fun.fengwk.kkstudio.canvas.function.CanvasJson.JsonObject;
import fun.fengwk.kkstudio.canvas.function.CanvasResourceKind;
import fun.fengwk.kkstudio.plugin.opencli.OpenCliHubClient.Execution;
import fun.fengwk.kkstudio.plugin.opencli.OpenCliHubClient.ExecutionStatus;

import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/** 通过 OpenCLI Hub + chatgpt-agent 执行 GPT Image 2。 */
public class GptImage2CanvasFunctionAdapter implements CanvasFunctionAdapter {

  static final long MAX_REFERENCE_SIZE = 20L * 1024 * 1024;
  public static final String FUNCTION_NAME = "gpt-image-2";
  private static final String PRODUCT = "GPT Image";

  private static final JsonObject ARGS_SCHEMA =
      CanvasJson.parseObject(
          """
          {
            "type": "object",
            "description": "GPT Image 2 parameters",
            "additionalProperties": false,
            "properties": {
              "prompt": {
                "type": "string",
                "description": "Prompt text"
              },
              "ratio": {
                "type": "string",
                "description": "Aspect ratio",
                "enum": ["auto", "1:1", "3:4", "9:16", "4:3", "16:9"],
                "default": "auto"
              },
              "references": {
                "type": "array",
                "description": "Reference images",
                "items": {
                  "type": "resourceReference",
                  "description": "Reference resource"
                },
                "minItems": 0,
                "maxItems": 20
              }
            },
            "required": ["prompt"]
          }
          """);

  private static final CanvasFunctionDefinition DEFINITION =
      CanvasFunctionDefinition.of(
          FUNCTION_NAME,
          "GPT Image 2",
          ARGS_SCHEMA,
          CanvasResourceKind.IMAGE,
          new CanvasFunctionReferencePolicy(Set.of(CanvasResourceKind.IMAGE), 20, Map.of()));

  private final OpenCliSettings settings;
  private final OpenCliHubClient client;
  private final OpenCliReferenceUploader uploader;
  private final OpenCliExecutions executions;

  public GptImage2CanvasFunctionAdapter(OpenCliSettings settings, OpenCliHubClient client) {
    this(settings, client, Clock.systemUTC(), Thread::sleep);
  }

  GptImage2CanvasFunctionAdapter(
      OpenCliSettings settings,
      OpenCliHubClient client,
      Clock clock,
      OpenCliExecutions.Sleeper sleeper) {
    this.settings = Objects.requireNonNull(settings, "settings");
    this.client = Objects.requireNonNull(client, "client");
    uploader = new OpenCliReferenceUploader(client);
    executions = new OpenCliExecutions(client, PRODUCT, clock, sleeper);
  }

  @Override
  public List<CanvasFunctionDefinition> functions() {
    return List.of(DEFINITION);
  }

  @Override
  public boolean enabled() {
    return settings.enabled() && settings.gptImage2().paidEnabled();
  }

  @Override
  public String unavailableReason() {
    return enabled() ? null : "GPT Image 2 generation is disabled";
  }

  @Override
  public void preflight(CanvasFunctionFrozenRun run) {
    if (!FUNCTION_NAME.equals(run.definition().name())) {
      throw new IllegalArgumentException(
          "unsupported GPT Image function: " + run.definition().name());
    }
    String prompt = extractText(run.args(), "prompt");
    if (prompt == null || prompt.isBlank()) {
      throw new IllegalArgumentException("GPT Image prompt must not be blank");
    }
    if (run.manifest().size() > 20) {
      throw new IllegalArgumentException("GPT Image accepts at most 20 references");
    }
    for (CanvasFunctionFrozenReference reference : run.manifest()) {
      if (reference.kind() != CanvasResourceKind.IMAGE
          || !reference.mediaType().toLowerCase().startsWith("image/")
          || reference.sizeBytes() <= 0L
          || reference.sizeBytes() > MAX_REFERENCE_SIZE) {
        throw new IllegalArgumentException(
            "GPT Image references must be image/* and at most 20 MiB each");
      }
    }
  }

  @Override
  public Optional<CanvasFunctionSubmission> prepare(
      CanvasFunctionExecutionContext context, CanvasFunctionFrozenRun run) {
    preflight(run);
    Map<String, Object> state = OpenCliAdapterState.copy(run.adapterState());
    List<String> argv = buildArgv(run, uploader.uploadAll(context, run, state));
    return Optional.of(
        new OpenCliSubmission(
            client, PRODUCT, argv, settings.gptImage2().hubExecutionTimeoutMillis(), state));
  }

  @Override
  public List<UUID> execute(CanvasFunctionExecutionContext context, CanvasFunctionFrozenRun run) {
    preflight(run);
    Map<String, Object> state = OpenCliAdapterState.copy(run.adapterState());
    String executionId =
        OpenCliAdapterState.optionalString(state, OpenCliAdapterState.EXECUTION_ID);
    if (executionId == null) {
      throw OpenCliSubmission.outcomeUnknown(PRODUCT);
    }

    List<OpenCliAdapterState.UploadedInput> uploads = OpenCliAdapterState.uploads(state);
    OpenCliAdapterState.requireCompleteUploads(run, uploads);

    Execution execution =
        executions.awaitTerminal(
            context, executionId, Duration.ofMillis(settings.gptImage2().maxWaitMillis()));
    if (execution.status() != ExecutionStatus.SUCCEEDED) {
      throw new CanvasFunctionFailedException(
          "GPT Image generation ended as " + execution.status());
    }
    if (execution.resources().size() != 1
        || !execution.resources().get(0).mimeType().toLowerCase().startsWith("image/")) {
      throw new CanvasFunctionFailedException("GPT Image did not return exactly one image");
    }
    context.checkpoint("GPT_IMAGE_MATERIALIZING", state);
    return List.of(executions.saveOutput(context, run.output(0), execution.resources().get(0)));
  }

  @Override
  public void cancel(CanvasFunctionFrozenRun run) {
    String executionId =
        OpenCliAdapterState.optionalString(run.adapterState(), OpenCliAdapterState.EXECUTION_ID);
    if (executionId != null) {
      client.cancelPendingBestEffort(executionId);
    }
  }

  private List<String> buildArgv(
      CanvasFunctionFrozenRun run, List<OpenCliAdapterState.UploadedInput> uploads) {
    OpenCliAdapterState.requireCompleteUploads(run, uploads);
    String ratio = extractText(run.args(), "ratio", "auto");
    String prompt = extractText(run.args(), "prompt");
    String instruction =
        """
        Use GPT Image 2 to generate exactly one image with aspect ratio %s.
        This is a zero-context request: do not rely on any earlier conversation.
        The attached files are reference images in the exact order supplied. Each inline marker \
        [Reference image N] in the user request refers to attachment N.
        Preserve the user's original wording and the reference relationships.
        You must produce exactly one downloadable image artifact and no additional file artifacts.

        User request:
        ---
        %s
        ---
        """
            .formatted(ratio, prompt)
            .strip();
    List<String> argv = new ArrayList<>();
    argv.addAll(List.of("chatgpt-agent", "ask", instruction));
    for (OpenCliAdapterState.UploadedInput upload : uploads) {
      argv.add("--file");
      argv.add(upload.resourcePath());
    }
    argv.add("--timeout");
    argv.add(Integer.toString(settings.gptImage2().askTimeoutSeconds()));
    return List.copyOf(argv);
  }
}
