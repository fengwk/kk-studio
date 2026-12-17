package fun.fengwk.kkstudio.web.advice;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.ResolvableType;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpInputMessage;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import fun.fengwk.kkstudio.platform.i18n.MessageService;
import fun.fengwk.kkstudio.web.StrictHttpJsonMapperTestSupport;
import fun.fengwk.kkstudio.web.StrictJsonHttpMessageConverter;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 公开 JSON 请求体的传输上限：超限请求在流式读取达到上限 + 1 字节时立即失败为 413，未超限的请求照常处理。
 *
 * <p>上限按线上字节数判定，与请求体内容无关；错误经既有 {@link ProblemAdvice} 输出 problem+json，类别仍为 {@code validation}。
 */
class RequestBodySizeLimitTest {

  private static final int LIMIT = StrictJsonHttpMessageConverter.MAX_BODY_BYTES;

  private MockMvc mockMvc;

  @BeforeEach
  void setUp() {
    mockMvc =
        MockMvcBuilders.standaloneSetup(new TestProbeController())
            .setMessageConverters(StrictHttpJsonMapperTestSupport.httpMessageConverter())
            .setControllerAdvice(new ProblemAdvice(new MessageService()))
            .build();
  }

  /** 内容完全合法且无害，超限的唯一后果是按字节数拒绝，且不回显请求体。 */
  @Test
  void validJsonAboveLimitIsRejectedBeforeParsing() throws Exception {
    mockMvc
        .perform(
            post("/test/text").contentType(MediaType.APPLICATION_JSON).content(body(LIMIT + 1)))
        .andExpect(status().isPayloadTooLarge())
        .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
        .andExpect(jsonPath("$.status").value(413))
        .andExpect(jsonPath("$.code").value("validation"))
        .andExpect(jsonPath("$.detail").value("request body is too large"));
  }

  /** 边界含上限本身：恰好等于上限的请求仍被接受，不引入 off-by-one 拒绝。 */
  @Test
  void bodyExactlyAtLimitIsAccepted() throws Exception {
    mockMvc
        .perform(post("/test/text").contentType(MediaType.APPLICATION_JSON).content(body(LIMIT)))
        .andExpect(status().isOk());
  }

  /** 无 Content-Length 的分块流式超限请求必须在读到上限 + 1 字节瞬间中止，绝不继续消费后续流。 */
  @Test
  void streamingLimitAbortsAtLimitPlusOneWithoutReadingRemainingStream() {
    StrictJsonHttpMessageConverter converter =
        StrictHttpJsonMapperTestSupport.httpMessageConverter();
    byte[] prefix = "{\"text\":\"hello\"}".getBytes(StandardCharsets.UTF_8);
    long virtualLength = LIMIT + 1_000_000L;
    AtomicLong bytesRead = new AtomicLong();

    HttpInputMessage chunked =
        new HttpInputMessage() {
          private final HttpHeaders headers = new HttpHeaders();

          {
            headers.setContentType(MediaType.APPLICATION_JSON);
          }

          @Override
          public InputStream getBody() {
            return new VirtualPaddedJsonStream(prefix, virtualLength, bytesRead);
          }

          @Override
          public HttpHeaders getHeaders() {
            return headers;
          }
        };

    ResponseStatusException error =
        assertThrows(
            ResponseStatusException.class,
            () -> converter.read(ResolvableType.forClass(TextDTO.class), chunked, null));
    assertEquals(HttpStatus.PAYLOAD_TOO_LARGE, error.getStatusCode());
    assertEquals("request body is too large", error.getReason());
    assertEquals(LIMIT + 1L, bytesRead.get());
  }

  /** 请求头声明的 Content-Length 已超限时直接 413，不触碰底层输入流。 */
  @Test
  void oversizedContentLengthRejectsWithoutReadingStream() {
    StrictJsonHttpMessageConverter converter =
        StrictHttpJsonMapperTestSupport.httpMessageConverter();
    HttpInputMessage declaredOversized =
        new HttpInputMessage() {
          private final HttpHeaders headers = new HttpHeaders();

          {
            headers.setContentType(MediaType.APPLICATION_JSON);
            headers.setContentLength(LIMIT + 1L);
          }

          @Override
          public InputStream getBody() {
            throw new AssertionError(
                "body stream must not be opened when Content-Length exceeds limit");
          }

          @Override
          public HttpHeaders getHeaders() {
            return headers;
          }
        };

    ResponseStatusException error =
        assertThrows(
            ResponseStatusException.class,
            () -> converter.read(ResolvableType.forClass(TextDTO.class), declaredOversized, null));
    assertEquals(HttpStatus.PAYLOAD_TOO_LARGE, error.getStatusCode());
    assertEquals("request body is too large", error.getReason());
  }

  /** 普通大小的请求不受上限影响。 */
  @Test
  void smallBodyStillValidatesAndSucceeds() throws Exception {
    mockMvc
        .perform(
            post("/test/text")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"text\":\"hello\"}"))
        .andExpect(status().isOk());
    mockMvc
        .perform(post("/test/text").contentType(MediaType.APPLICATION_JSON).content("{}"))
        .andExpect(status().isBadRequest());
  }

  /** 生成恰好 {@code size} 个 UTF-8 字节的合法 JSON 文档。 */
  private static byte[] body(int size) {
    byte[] prefix = "{\"text\":\"hello\"}".getBytes(StandardCharsets.UTF_8);
    byte[] body = Arrays.copyOf(prefix, size);
    Arrays.fill(body, prefix.length, size, (byte) ' ');
    return body;
  }

  /** 按需生成前缀加空格填充的虚拟流，用于验证流式边界截断而不分配超限字节数组。 */
  private static final class VirtualPaddedJsonStream extends InputStream {
    private final byte[] prefix;
    private final long totalLength;
    private final AtomicLong bytesRead;
    private long position;

    VirtualPaddedJsonStream(byte[] prefix, long totalLength, AtomicLong bytesRead) {
      this.prefix = prefix;
      this.totalLength = totalLength;
      this.bytesRead = bytesRead;
    }

    @Override
    public int read() {
      if (position >= totalLength) {
        return -1;
      }
      int value = position < prefix.length ? (prefix[(int) position] & 0xFF) : ' ';
      position++;
      bytesRead.incrementAndGet();
      return value;
    }

    @Override
    public int read(byte[] buffer, int offset, int length) {
      if (position >= totalLength) {
        return -1;
      }
      int count = (int) Math.min(length, totalLength - position);
      for (int i = 0; i < count; i++) {
        buffer[offset + i] = position < prefix.length ? prefix[(int) position] : (byte) ' ';
        position++;
      }
      bytesRead.addAndGet(count);
      return count;
    }
  }

  @RestController
  static final class TestProbeController {

    @PostMapping("/test/text")
    public void text(@RequestBody TextDTO body) {}
  }

  record TextDTO(String text) {}
}
