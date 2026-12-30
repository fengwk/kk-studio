package fun.fengwk.kkstudio.platform.catalog.modelcatalog;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import fun.fengwk.kkstudio.platform.catalog.dto.ModelCatalogCandidateDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.ModelCatalogPageDTO;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 6 小时内存缓存与 single-flight 的模型目录服务。
 *
 * <p>刷新失败保留上次成功候选及其过期时间，只记录错误；成功才更新缓存时间。
 */
@Slf4j
@Component
public class ModelCatalogService {

  static final Duration TTL = Duration.ofHours(6);
  static final int DEFAULT_PAGE_SIZE = 20;
  static final int MAX_PAGE_SIZE = 50;
  static final int MAX_QUERY_LENGTH = 200;
  static final int MAX_CURSOR_LENGTH = 512;
  private static final String REFRESH_FAILED = "catalog refresh failed";

  private final ModelCatalogTransport transport;
  private final ModelsDevCatalogParser parser;
  private final Clock clock;
  private final CatalogState state = new CatalogState();
  private final Object lock = new Object();
  private final AtomicLong generation = new AtomicLong();

  @Autowired
  public ModelCatalogService(ModelCatalogTransport transport, ModelsDevCatalogParser parser) {
    this(transport, parser, Clock.systemUTC());
  }

  ModelCatalogService(ModelCatalogTransport transport, ModelsDevCatalogParser parser, Clock clock) {
    this.transport = Objects.requireNonNull(transport, "transport");
    this.parser = Objects.requireNonNull(parser, "parser");
    this.clock = Objects.requireNonNull(clock, "clock");
  }

  /** 按需加载后返回有界候选页；若有加载任务则等待其完成，下载超时不涵盖排队和解析。 */
  public ModelCatalogPageDTO page(String query, String cursor, int pageSize) {
    Load load = null;
    synchronized (lock) {
      if (state.snapshot == null || expired(state)) {
        startLoadLocked(state);
      }
      if (state.loading) {
        load = new Load(state.loadGeneration, state.load);
      }
    }
    if (load != null) {
      try {
        load.future().join();
      } catch (CompletionException failure) {
        // 常规失败已写入目录状态；意外失败只记录类型，不暴露异常详情。
        Throwable cause = failure.getCause();
        if (!(cause instanceof RuntimeException)) {
          log.warn(
              "model catalog load {} ended unexpectedly: {}",
              load.generation(),
              (cause == null ? failure : cause).getClass().getSimpleName());
        }
      }
    }
    synchronized (lock) {
      return pageLocked(state, query, cursor, pageSize);
    }
  }

  /** 手动刷新目录；存在进行中的 single-flight 时直接复用。 */
  public ModelCatalogPageDTO refresh() {
    synchronized (lock) {
      startLoadLocked(state);
      return pageLocked(state, null, null, DEFAULT_PAGE_SIZE);
    }
  }

  private void startLoadLocked(CatalogState state) {
    if (state.loading) {
      return;
    }
    long loadGeneration = generation.incrementAndGet();
    state.loading = true;
    state.loadGeneration = loadGeneration;
    state.error = null;
    CompletableFuture<Void> future =
        CompletableFuture.runAsync(
            () -> {
              List<ModelCatalogCandidateDTO> candidates = null;
              Instant fetchedAt = null;
              String failure = REFRESH_FAILED;
              try {
                candidates = List.copyOf(parser.parse(transport.fetch()));
                fetchedAt = Instant.now(clock);
              } catch (RuntimeException error) {
                failure = message(error);
                throw error;
              } finally {
                synchronized (lock) {
                  if (state.loadGeneration == loadGeneration) {
                    if (fetchedAt != null) {
                      state.snapshot = candidates;
                      state.fetchedAt = fetchedAt;
                    }
                    state.error = fetchedAt == null ? failure : null;
                    state.generation = loadGeneration;
                    state.loading = false;
                    state.load = null;
                  }
                }
              }
            });
    state.load = future;
  }

  private ModelCatalogPageDTO pageLocked(
      CatalogState state, String query, String cursor, int pageSize) {
    int size = pageSize <= 0 ? DEFAULT_PAGE_SIZE : Math.min(pageSize, MAX_PAGE_SIZE);
    String generationText = Long.toString(state.generation);
    int offset = cursorOffset(cursor, generationText);
    List<ModelCatalogCandidateDTO> filtered = filter(state.snapshot, query);
    int from = Math.min(offset, filtered.size());
    int to = Math.min(from + size, filtered.size());
    ModelCatalogPageDTO page = new ModelCatalogPageDTO();
    page.setGeneration(state.generation);
    page.setLoading(state.loading);
    page.setError(state.error);
    page.setItems(List.copyOf(filtered.subList(from, to)));
    page.setNextCursor(to < filtered.size() ? encodeCursor(generationText, to) : null);
    return page;
  }

  private static List<ModelCatalogCandidateDTO> filter(
      List<ModelCatalogCandidateDTO> candidates, String query) {
    if (candidates == null || candidates.isEmpty()) {
      return List.of();
    }
    String needle = normalizeQuery(query);
    List<ModelCatalogCandidateDTO> filtered = new ArrayList<>();
    for (ModelCatalogCandidateDTO candidate : candidates) {
      if (needle.isEmpty() || matches(candidate, needle)) {
        filtered.add(candidate);
      }
    }
    filtered.sort(
        Comparator.comparing(
                (ModelCatalogCandidateDTO candidate) ->
                    candidate.getProvider() == null ? "" : candidate.getProvider(),
                String.CASE_INSENSITIVE_ORDER)
            .thenComparing(
                candidate -> candidate.getModelId() == null ? "" : candidate.getModelId(),
                String.CASE_INSENSITIVE_ORDER));
    return filtered;
  }

  private static String normalizeQuery(String query) {
    if (query == null) {
      return "";
    }
    String normalized = query.strip();
    if (normalized.length() > MAX_QUERY_LENGTH) {
      normalized = normalized.substring(0, MAX_QUERY_LENGTH);
    }
    return normalized.toLowerCase(Locale.ROOT);
  }

  private static boolean matches(ModelCatalogCandidateDTO candidate, String needle) {
    return contains(candidate.getName(), needle)
        || contains(candidate.getProvider(), needle)
        || contains(candidate.getModelId(), needle);
  }

  private static boolean contains(String value, String needle) {
    return value != null && value.toLowerCase(Locale.ROOT).contains(needle);
  }

  private boolean expired(CatalogState state) {
    return state.fetchedAt == null || !state.fetchedAt.plus(TTL).isAfter(Instant.now(clock));
  }

  private static int cursorOffset(String cursor, String generation) {
    if (cursor == null || cursor.isBlank() || cursor.length() > MAX_CURSOR_LENGTH) {
      return 0;
    }
    try {
      String decoded = new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8);
      int split = decoded.indexOf(':');
      if (split < 0 || !decoded.substring(0, split).equals(generation)) {
        return 0;
      }
      return Math.max(0, Integer.parseInt(decoded.substring(split + 1)));
    } catch (IllegalArgumentException error) {
      return 0;
    }
  }

  private static String encodeCursor(String generation, int offset) {
    return Base64.getUrlEncoder()
        .withoutPadding()
        .encodeToString((generation + ":" + offset).getBytes(StandardCharsets.UTF_8));
  }

  private static String message(Throwable error) {
    String message = error.getMessage();
    return message == null || message.isBlank() ? REFRESH_FAILED : message;
  }

  private static final class CatalogState {

    private List<ModelCatalogCandidateDTO> snapshot;
    private Instant fetchedAt;
    private long generation;
    private boolean loading;
    private long loadGeneration;
    private String error;
    private CompletableFuture<Void> load;
  }

  private record Load(long generation, CompletableFuture<Void> future) {}
}
