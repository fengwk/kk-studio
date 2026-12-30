package fun.fengwk.kkstudio.platform.harness.read;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;

import fun.fengwk.kkstudio.platform.storage.ReadDeadline;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Arrays;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 受管文本格式化的契约测试：受管文本与本地 {@code fs.read} 必须同契约，窗口状态机由 {@link TextReadWindow} 提供。
 *
 * <p>本类覆盖适配器职责：替换式 UTF-8 解码、首个字符 BOM 剥离、参数校验、扫描超时/中断与 IO 失败的映射，以及受管入口的端到端窗口结果，包括空范围、 51200
 * 字节正文预算、截断元数据与“续读位置可无损重构全部源内容”。
 */
class TextReadWindowFormatTest {

  private static final byte[] UTF8_BOM = new byte[] {(byte) 0xEF, (byte) 0xBB, (byte) 0xBF};

  /** 截断输出的续读位置：{@code next: <line>:<column>}。 */
  private static final Pattern NEXT_PATTERN = Pattern.compile("(?m)^next: (\\d+):(\\d+)$");

  /** 编号正文行：可选左填充数字 + {@code |} + 真实文件内容。 */
  private static final Pattern BODY_PATTERN = Pattern.compile(" *([0-9]+)\\|(.*)");

  private static ReadDeadline deadline() {
    return ReadDeadline.after(Duration.ofMinutes(1));
  }

  private static String format(
      String content, Integer offset, Integer limit, Integer columnOffset) {
    return TextReadWindow.format(
        new ByteArrayInputStream(content.getBytes(StandardCharsets.UTF_8)),
        offset,
        limit,
        columnOffset,
        "test.txt",
        "unsupported",
        deadline());
  }

  /** 空资源输出明确空范围；lsp 不可用时整行省略。 */
  @Test
  void emptyInputReportsEmptyRange() {
    assertEquals(
        String.join("\n", "path: test.txt", "ends_with_newline: no", "range: empty"),
        TextReadWindow.format(
            new ByteArrayInputStream(new byte[0]),
            1,
            200,
            null,
            "test.txt",
            "unsupported",
            deadline()));
  }

  /** 分页窗口：offset/limit 生效，未到 EOF 时给出 line_limit 截断与下一行位置。 */
  @Test
  @ResourceLock(Resources.LOCALE)
  void offsetAndLimitProduceWindowAndLineLimitTruncation() {
    String input = "one\ntwo\nthree\nfour\n";
    String result = format(input, 2, 2, null);
    Locale previous = Locale.getDefault(Locale.Category.FORMAT);
    try {
      Locale.setDefault(Locale.Category.FORMAT, Locale.forLanguageTag("ar-EG-u-nu-arab"));
      assertEquals(result, format(input, 2, 2, null));
    } finally {
      Locale.setDefault(Locale.Category.FORMAT, previous);
    }

    assertEquals(
        String.join(
            "\n",
            "path: test.txt",
            "ends_with_newline: yes",
            "range: 2:1-3:5",
            "truncated: yes",
            "truncation_reason: line_limit",
            "next: 4:1",
            "",
            "2|two",
            "3|three",
            "",
            "[TRUNCATED: More file content remains. Next: offset=4.]"),
        result);
  }

  /** CRLF、孤立 CR 与 LF 都作为行边界归一化，且不丢字符。 */
  @Test
  void crlfAndLoneCrAreLineBoundaries() {
    assertEquals(
        String.join(
            "\n",
            "path: test.txt",
            "ends_with_newline: no",
            "range: 1:1-3:1",
            "",
            "1|a",
            "2|b",
            "3|c"),
        format("a\r\nb\rc", 1, 200, null));
  }

  /** 起点超过 EOF 时输出明确空范围而不是伪造空正文行。 */
  @Test
  void offsetBeyondTotalLinesReportsEmptyRange() {
    String result = format("line1\nline2\n", 5, 200, null);
    assertEquals(
        String.join("\n", "path: test.txt", "ends_with_newline: yes", "range: empty"), result);
  }

  /** 单行按完整长度返回：3000 码点整行可读。 */
  @Test
  void longLineIsNotTruncated() {
    String longLine = "a".repeat(3000);
    String result = format(longLine, 1, 200, null);

    assertTrue(result.contains("range: 1:1-1:3000"), result);
    assertTrue(result.contains("1|" + longLine), result);
    assertFalse(result.contains("truncated"), result);
  }

  /** column_offset 只作用于起始行片段，后续行按 limit 返回。 */
  @Test
  void columnOffsetSlicesOnlyFirstLineAndKeepsFollowingLines() {
    String result = format("abcdefghij\nklmnop\n", 1, 200, 4);

    assertEquals(
        String.join(
            "\n",
            "path: test.txt",
            "ends_with_newline: yes",
            "range: 1:4-2:6",
            "",
            "1|defghij",
            "2|klmnop"),
        result);
  }

  /** column_offset 超过有效目标行长度时报错；无字符空行的合法端点是第 1 列。 */
  @Test
  void columnOffsetBeyondLineLengthThrowsWhileEmptyLineEndpointIsValid() {
    PlatformReadException failure =
        assertThrows(PlatformReadException.class, () -> format("abc", 1, 200, 10));
    assertTrue(
        failure.getMessage().contains("column_offset 10 is out of range: line 1 has 3 columns"),
        failure.getMessage());

    assertEquals(
        String.join("\n", "path: test.txt", "ends_with_newline: yes", "range: 1:1-1:1", "", "1|"),
        format("\n", 1, 200, 1));
  }

  /** 正文预算 51200 字节：行内命中预算时截断并指向第一个未返回字符。 */
  @Test
  void characterBudgetCutsMidLineAtSixtyThousandCodePoints() {
    String result = format("a".repeat(70000), 1, 2000, null);

    assertTrue(
        result.startsWith(
            String.join(
                "\n",
                "path: test.txt",
                "ends_with_newline: no",
                "range: 1:1-1:51200",
                "truncated: yes",
                "truncation_reason: byte_limit",
                "next: 1:51201",
                "")),
        result);
    String bodyLine =
        result.lines().filter(line -> line.startsWith("1|")).findFirst().orElseThrow();
    assertEquals(51200, bodyLine.substring(2).length());
  }

  /** 预算恰好命中 EOF 不算截断。 */
  @Test
  void characterBudgetExactlyAtEofIsNotTruncation() {
    String result = format("a".repeat(51200), 1, 2000, null);

    assertTrue(
        result.startsWith("path: test.txt\nends_with_newline: no\nrange: 1:1-1:51200\n"), result);
    assertFalse(result.contains("truncated"), result);
  }

  /** 增补平面码点（4 字节 UTF-8）在预算边界按完整码点切断，不留半代理项。 */
  @Test
  void supplementaryPlaneCodePointIsNotSplitAtBudgetBoundary() {
    String result = format("a".repeat(51196) + "🚀" + "b".repeat(5), 1, 2000, null);

    String bodyLine =
        result.lines().filter(line -> line.startsWith("1|")).findFirst().orElseThrow();
    String fragment = bodyLine.substring(2);
    assertEquals(51197, fragment.codePointCount(0, fragment.length()));
    assertTrue(fragment.endsWith("🚀"), fragment.substring(fragment.length() - 4));
    assertTrue(result.contains("next: 1:51198"), result);
  }

  /** 增补平面码点恰好落在解码缓冲区边界时仍是完整码元对，正文与列计数都按码点计算。 */
  @Test
  void supplementaryCodePointAtDecodeBufferBoundaryStaysIntact() {
    String content = "a".repeat(8191) + "🚀" + "tail";

    String result = format(content, 1, 2000, null);

    assertTrue(result.contains("range: 1:1-1:8196"), result);
    String body = result.lines().filter(line -> line.startsWith("1|")).findFirst().orElseThrow();
    assertEquals(content, body.substring(2));
  }

  /** ends_with_newline 与总行数来自整资源扫描：窗口截断在资源中部时依然准确。 */
  @Test
  void endsWithNewlineAndTotalsDescribeWholeResource() {
    String result = format("alpha\nbeta\ngamma", 1, 1, null);

    assertTrue(result.contains("ends_with_newline: no"), result);
    assertTrue(result.contains("1|alpha"), result);
    assertTrue(result.contains("truncation_reason: line_limit"), result);
    assertTrue(result.contains("next: 2:1"), result);
  }

  /**
   * BOM 只剥离一次，且严格只作用于流的第 1 个字符。
   *
   * <p>测试意图：回退保护“首个非普通字符（换行、代理项对、解码块边界）之后出现的 {@code \uFEFF} 被误当作 BOM 吞掉”的缺陷；正文里的 {@code \uFEFF}
   * 是真实内容，必须逐字符返回。
   */
  @Test
  void byteOrderMarkIsStrippedOnlyAtTheVeryStart() {
    assertTrue(
        TextReadWindow.format(
                new ByteArrayInputStream(withLeadingBom("bom-text\n")),
                1,
                200,
                null,
                "test.txt",
                "unsupported",
                deadline())
            .contains("range: 1:1-1:8"));

    String afterNewline = format("\n\uFEFFx", 1, 200, null);
    assertTrue(afterNewline.contains("1|"), afterNewline);
    assertTrue(afterNewline.contains("2|\uFEFFx"), afterNewline);

    // 代理项对只算一个码点：正文三段 = 😀 + \uFEFF + x。
    String afterSurrogatePair = format("😀\uFEFFx", 1, 200, null);
    assertTrue(afterSurrogatePair.contains("1|😀\uFEFFx"), afterSurrogatePair);
    assertTrue(afterSurrogatePair.contains("range: 1:1-1:3"), afterSurrogatePair);

    String afterDecodeBlock = format("a".repeat(8191) + "\uFEFF" + "x", 1, 2000, null);
    assertTrue(afterDecodeBlock.contains("\uFEFFx"), afterDecodeBlock);
    assertTrue(afterDecodeBlock.contains("range: 1:1-1:8193"), afterDecodeBlock);
  }

  private static byte[] withLeadingBom(String content) {
    byte[] body = content.getBytes(StandardCharsets.UTF_8);
    byte[] all = new byte[UTF8_BOM.length + body.length];
    System.arraycopy(UTF8_BOM, 0, all, 0, UTF8_BOM.length);
    System.arraycopy(body, 0, all, UTF8_BOM.length, body.length);
    return all;
  }

  /**
   * 前 8000 字节内的 NUL 判定为二进制；非法 UTF-8 不拒绝，按最大子部分替换为 U+FFFD。
   *
   * <p>测试意图：二进制探测只看原始字节开头 8000 字节，不合法 UTF-8 不能被说成二进制，也不能阻止读取。
   */
  @Test
  void binaryAndInvalidUtf8AreHandledDistinctly() {
    PlatformReadException binary =
        assertThrows(
            PlatformReadException.class,
            () ->
                TextReadWindow.format(
                    new ByteArrayInputStream(new byte[] {'a', 0, 'b'}),
                    1,
                    200,
                    null,
                    "test.bin",
                    "unsupported",
                    deadline()));
    assertEquals(
        "test.bin is a binary file (it contains NUL bytes); read supports text files, directories"
            + " and supported media.",
        binary.getMessage());

    String replaced =
        TextReadWindow.format(
            new ByteArrayInputStream(new byte[] {(byte) 0xC0, (byte) 0xAF}),
            1,
            200,
            null,
            "test.txt",
            "unsupported",
            deadline());
    assertTrue(replaced.contains("1|\uFFFD\uFFFD"), replaced);
  }

  /** 非法 UTF-8 按 Unicode 3.9 / WHATWG 的最大子部分规则替换，与 Daemon codec 示例一致。 */
  @Test
  void invalidUtf8IsReplacedPerMaximalSubpart() {
    assertEquals(
        "\uFFFDA",
        body(
            TextReadWindow.format(
                new ByteArrayInputStream(new byte[] {(byte) 0xE4, (byte) 0xB8, 0x41}),
                1,
                200,
                null,
                "test.txt",
                "unsupported",
                deadline())));
    assertEquals(
        "\uFFFD\uFFFD\uFFFD",
        body(
            TextReadWindow.format(
                new ByteArrayInputStream(new byte[] {(byte) 0xED, (byte) 0xA0, (byte) 0x80}),
                1,
                200,
                null,
                "test.txt",
                "unsupported",
                deadline())));
    assertEquals(
        "\uFFFD\uFFFD",
        body(
            TextReadWindow.format(
                new ByteArrayInputStream(new byte[] {(byte) 0xC0, (byte) 0xAF}),
                1,
                200,
                null,
                "test.txt",
                "unsupported",
                deadline())));
    // 末尾被截断的序列整体替换为一个 U+FFFD。
    assertEquals(
        "\uFFFD",
        body(
            TextReadWindow.format(
                new ByteArrayInputStream(new byte[] {(byte) 0xE4, (byte) 0xB8}),
                1,
                200,
                null,
                "test.txt",
                "unsupported",
                deadline())));
  }

  /** 逐字节读取与整块读取得到完全相同的替换结果，解码状态可跨读取块续接。 */
  @Test
  void streamingAndWholeFileReplacementAgree() {
    byte[] bytes =
        new byte[] {
          (byte) 0xE4,
          (byte) 0xB8,
          0x41,
          (byte) 0xED,
          (byte) 0xA0,
          (byte) 0x80,
          (byte) 0xC0,
          (byte) 0xAF,
          (byte) 0xF0,
          (byte) 0x9F,
          0x41
        };

    String whole =
        TextReadWindow.format(
            new ByteArrayInputStream(bytes), 1, 200, null, "test.txt", "unsupported", deadline());
    String streamed =
        TextReadWindow.format(
            chunkedBytes(bytes, 1), 1, 200, null, "test.txt", "unsupported", deadline());

    assertEquals(whole, streamed);
    assertEquals("\uFFFDA" + "\uFFFD".repeat(6) + "A", body(whole));
  }

  /** 二进制窗口按原始字节计数：非法序列的替换不会改变后续 NUL 的真实偏移。 */
  @Test
  void nulProbeUsesRawByteOffsetsAcrossInvalidSequences() {
    byte[] text = new byte[8001];
    Arrays.fill(text, (byte) 'a');
    text[7999] = (byte) 0x80;
    text[8000] = 0;
    assertTrue(
        TextReadWindow.format(
                new ByteArrayInputStream(text),
                1,
                200,
                null,
                "probe.txt",
                "unsupported",
                deadline())
            .contains("\u0000"));

    byte[] binary = new byte[8001];
    Arrays.fill(binary, (byte) 'a');
    binary[7998] = (byte) 0x80;
    binary[7999] = 0;
    PlatformReadException failure =
        assertThrows(
            PlatformReadException.class,
            () ->
                TextReadWindow.format(
                    new ByteArrayInputStream(binary),
                    1,
                    200,
                    null,
                    "probe.bin",
                    "unsupported",
                    deadline()));
    assertTrue(failure.getMessage().contains("it contains NUL bytes"), failure.getMessage());
  }

  private static String body(String output) {
    return output
        .lines()
        .filter(line -> line.startsWith("1|"))
        .findFirst()
        .orElseThrow()
        .substring(2);
  }

  private static InputStream chunkedBytes(byte[] bytes, int chunk) {
    return new InputStream() {
      private int index;

      @Override
      public int read(byte[] buffer, int offset, int length) {
        if (index >= bytes.length) {
          return -1;
        }
        int count = Math.min(Math.min(length, chunk), bytes.length - index);
        System.arraycopy(bytes, index, buffer, offset, count);
        index += count;
        return count;
      }

      @Override
      public int read() {
        return index < bytes.length ? bytes[index++] & 0xFF : -1;
      }
    };
  }

  /** 二进制探测窗口为前 8000 字节：窗口内的 NUL 是二进制，越过窗口的 NUL 按文本返回。 */
  @Test
  void nulIsBinaryOnlyInsideTheFirstEightThousandBytes() {
    assertBinary("inside", 7999);
    assertText("at-boundary", 8000);
    assertText("after-boundary", 8001);
  }

  /** UTF-8 BOM 不影响文本读取：仍从首字符开始显示正文，且不参与二进制判定。 */
  @Test
  void byteOrderMarkKeepsWorking() {
    String output =
        TextReadWindow.format(
            new ByteArrayInputStream(withLeadingBom("bom-text\n")),
            1,
            200,
            null,
            "test.txt",
            "unsupported",
            deadline());
    assertTrue(output.contains("range: 1:1-1:8"), output);
    assertTrue(output.contains("1|bom-text"), output);

    // BOM 自身不引入 NUL：窗口开头的 NUL 仍按二进制拒绝。
    byte[] bomThenNul = new byte[UTF8_BOM.length + 1];
    System.arraycopy(UTF8_BOM, 0, bomThenNul, 0, UTF8_BOM.length);
    PlatformReadException failure =
        assertThrows(
            PlatformReadException.class,
            () ->
                TextReadWindow.format(
                    new ByteArrayInputStream(bomThenNul),
                    1,
                    200,
                    null,
                    "test.bin",
                    "unsupported",
                    deadline()));
    assertTrue(failure.getMessage().contains("it contains NUL bytes"), failure.getMessage());
  }

  private static void assertBinary(String label, int prefixLength) {
    byte[] bytes = withNulAt(prefixLength);
    PlatformReadException failure =
        assertThrows(
            PlatformReadException.class,
            () ->
                TextReadWindow.format(
                    new ByteArrayInputStream(bytes),
                    1,
                    200,
                    null,
                    "probe.bin",
                    "unsupported",
                    deadline()),
            label);
    assertTrue(failure.getMessage().contains("is a binary file (it contains NUL bytes)"), label);
  }

  private static void assertText(String label, int prefixLength) {
    byte[] bytes = withNulAt(prefixLength);
    String output =
        TextReadWindow.format(
            new ByteArrayInputStream(bytes), 1, 2000, null, "probe.txt", "unsupported", deadline());
    assertTrue(output.contains("\u0000"), label);
  }

  /** 在指定字节偏移处放置一个 NUL，其余位置为 ASCII。 */
  private static byte[] withNulAt(int offset) {
    byte[] bytes = new byte[offset + 4];
    Arrays.fill(bytes, (byte) 'a');
    bytes[offset] = 0;
    return bytes;
  }

  /** 参数非法时抛出确定性错误，不进入内容读取。 */
  @Test
  void invalidArgumentsAreRejected() {
    assertThrows(PlatformReadException.class, () -> format("text", 0, 200, null));
    assertThrows(PlatformReadException.class, () -> format("text", 1, 0, null));
    assertThrows(PlatformReadException.class, () -> format("text", 1, 2001, null));
    assertThrows(PlatformReadException.class, () -> format("text", 1, 200, 0));
  }

  /** lsp 状态是 header 最后一行：可用时输出，{@code unsupported} 时省略。 */
  @Test
  void lspStatusIsLastHeaderLineAndOmittedWhenUnsupported() {
    String supported =
        TextReadWindow.format(
            new ByteArrayInputStream("class App {}\n".getBytes(StandardCharsets.UTF_8)),
            1,
            200,
            null,
            "app.java",
            "supported (java)",
            deadline());
    assertTrue(
        supported.startsWith(
            "path: app.java\nends_with_newline: yes\nrange: 1:1-1:12\nlsp: supported (java)\n\n1|class App {}"),
        supported);

    String unsupported =
        TextReadWindow.format(
            new ByteArrayInputStream("class App {}\n".getBytes(StandardCharsets.UTF_8)),
            1,
            200,
            null,
            "app.java",
            "unsupported",
            deadline());
    assertFalse(unsupported.contains("lsp:"), unsupported);
  }

  /** 底层 IO 失败映射为受管读取失败，不把半截正文当作结果。 */
  @Test
  void streamFailuresAreMappedToPlatformReadException() {
    InputStream failing =
        new InputStream() {
          @Override
          public int read(byte[] buffer, int offset, int length) throws IOException {
            throw new IOException("stream closed");
          }

          @Override
          public int read() throws IOException {
            throw new IOException("stream closed");
          }
        };

    PlatformReadException failure =
        assertThrows(
            PlatformReadException.class,
            () ->
                TextReadWindow.format(
                    failing, 1, 200, null, "test.txt", "unsupported", deadline()));
    assertTrue(failure.getMessage().contains("cannot be read"), failure.getMessage());
  }

  /** 扫描期间线程被中断时以可区分的错误结束，不返回半截正文。 */
  @Test
  void interruptedScanFailsInsteadOfReturningPartialWindow() {
    InputStream interrupting =
        new InputStream() {
          @Override
          public int read() {
            Thread.currentThread().interrupt();
            return 'a';
          }
        };

    try {
      PlatformReadException failure =
          assertThrows(
              PlatformReadException.class,
              () ->
                  TextReadWindow.format(
                      interrupting, 1, 200, null, "test.txt", "unsupported", deadline()));
      assertTrue(failure.getMessage().contains("interrupted or timed out"), failure.getMessage());
    } finally {
      Thread.interrupted();
    }
  }

  /** 测试意图：扫描前或扫描中已超时应抛出受管读取异常。 */
  @Test
  void expiredDeadlineFailsScan() throws InterruptedException {
    ReadDeadline expired = ReadDeadline.after(Duration.ofMillis(10));
    Thread.sleep(15L);
    PlatformReadException error =
        assertThrows(
            PlatformReadException.class,
            () ->
                TextReadWindow.format(
                    new ByteArrayInputStream("hello\n".getBytes(StandardCharsets.UTF_8)),
                    1,
                    200,
                    null,
                    "test.txt",
                    "unsupported",
                    expired));
    assertTrue(error.getMessage().contains("interrupted or timed out"), error.getMessage());
  }

  /**
   * 大流只保留窗口，但总行数来自扫描到 EOF。
   *
   * <p>测试意图：证明流式扫描是线性读取（大流不会被整段驻留内存），且行数统计准确。
   */
  @Test
  void largeStreamKeepsWindowWithAccurateLineCount() {
    int bytes = 9 * 1024 * 1024;

    String head =
        TextReadWindow.format(
            generatedStream(bytes), 1, 1, null, "huge.txt", "unsupported", deadline());

    assertTrue(head.contains("range: 1:1-1:99"), head);
    assertTrue(head.contains("1|" + "a".repeat(99)), head);
    assertTrue(head.contains("truncated: yes"), head);
    assertTrue(head.contains("next: 2:1"), head);

    // 读取统计出的最后一行，证明总行数来自扫描到 EOF；再越过它必须是空范围。
    long lastLine = ((long) bytes - 1) / 100 + 1;
    String tail =
        TextReadWindow.format(
            generatedStream(bytes), (int) lastLine, 1, null, "huge.txt", "unsupported", deadline());
    assertTrue(tail.contains("range: " + lastLine + ":1-" + lastLine + ":84"), tail);
    String beyond =
        TextReadWindow.format(
            generatedStream(bytes),
            (int) lastLine + 1,
            1,
            null,
            "huge.txt",
            "unsupported",
            deadline());
    assertTrue(beyond.endsWith("range: empty"), beyond);
  }

  /** 续读位置必须能无损重构全部源内容：按 {@code next} 反复读取，正文片段按行拼接后与源文本逐行一致。 */
  @Test
  void successiveReadsReconstructEverySourceCharacter() {
    String firstLine = "a".repeat(150000);
    String secondLine = "b".repeat(70000);
    String thirdLine = "tail";
    String source = firstLine + "\n" + secondLine + "\n" + thirdLine + "\n";

    Map<Integer, StringBuilder> fragments = new TreeMap<>();
    int offset = 1;
    Integer columnOffset = 1;
    int attempts = 0;
    while (true) {
      String output =
          TextReadWindow.format(
              new ByteArrayInputStream(source.getBytes(StandardCharsets.UTF_8)),
              offset,
              2000,
              columnOffset,
              "test.txt",
              "unsupported",
              deadline());
      collectFragments(output, fragments);
      if (!output.contains("truncated: yes")) {
        break;
      }
      Matcher next = NEXT_PATTERN.matcher(output);
      assertTrue(next.find(), "截断输出必须给出 next 位置: " + output);
      offset = Integer.parseInt(next.group(1));
      columnOffset = Integer.parseInt(next.group(2));
      attempts++;
      assertTrue(attempts < 20, "续读次数异常");
    }

    assertEquals(3, fragments.size());
    assertEquals(firstLine, fragments.get(1).toString());
    assertEquals(secondLine, fragments.get(2).toString());
    assertEquals(thirdLine, fragments.get(3).toString());
  }

  /** 生成 {@code bytes} 字节的确定性文本流：每 100 字节一个有 99 个 {@code a} 的行。 */
  private static InputStream generatedStream(int bytes) {
    return new InputStream() {
      private int index;

      @Override
      public int read() {
        return index++ < bytes ? (index % 100 == 0 ? '\n' : 'a') : -1;
      }
    };
  }

  /** 把一次响应中的所有编号正文行片段按行号累加，用于验证续读不丢字符、不重复。 */
  private static void collectFragments(String output, Map<Integer, StringBuilder> fragments) {
    for (String line : output.split("\n", -1)) {
      Matcher body = BODY_PATTERN.matcher(line);
      if (body.matches()) {
        fragments
            .computeIfAbsent(Integer.parseInt(body.group(1)), key -> new StringBuilder())
            .append(body.group(2));
      }
    }
  }

  /** 输入流由调用方负责关闭：{@code format} 不能替调用方关闭资源。 */
  @Test
  void inputStreamIsNotClosedByFormat() {
    InputStream stream =
        new ByteArrayInputStream("content\n".getBytes(StandardCharsets.UTF_8)) {
          @Override
          public void close() {
            throw new AssertionError("format 不得关闭调用方输入流");
          }
        };

    assertTrue(
        TextReadWindow.format(stream, 1, 200, null, "test.txt", "unsupported", deadline())
            .contains("1|content"));
  }
}
