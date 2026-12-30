package fun.fengwk.kkstudio.web;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import fun.fengwk.kkstudio.platform.account.StudioAccountService;
import fun.fengwk.kkstudio.platform.account.StudioBrowserSession;
import fun.fengwk.kkstudio.platform.account.role.StudioRole;
import fun.fengwk.kkstudio.studio.ChatSpaceService;
import fun.fengwk.kkstudio.web.EnvironmentExecProcessIntegrationTest.CapabilityOutcome;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.LongFunction;

/** Exercises MCP over a live execution; only the external MCP peer is synthetic. */
final class RealMcpScenario {
  private static final JsonMapper JSON = JsonMapper.builder().build();
  private static final String SERVER = "fixture.inventory";
  private static final String TOOL = "stock.lookup";
  private static final String UNAVAILABLE = "tool operation is unavailable";
  private static final String DESCRIPTION = "Loopback inventory";
  private static final String TOOL_DESCRIPTION = "Look up synthetic stock";
  private static final JsonNode INPUT_SCHEMA =
      JSON.readTree(
          """
      {"type":"object","properties":{"sku":{"type":"string"},"limit":{"type":"integer"}},
       "required":["sku","limit"],"additionalProperties":false}
      """);

  private final StudioAccountService accounts;
  private final ChatSpaceService spaces;

  RealMcpScenario(StudioAccountService accounts, ChatSpaceService spaces) {
    this.accounts = accounts;
    this.spaces = spaces;
  }

  void run(Path temp, EnvironmentExecProcessIntegrationTest fixture, LongFunction<Long> newAgent)
      throws Exception {
    String password = "mcp-fixture-only";
    var owner = accounts.create("mcp-space-owner", password, StudioRole.USER).id();
    var actor = accounts.create("mcp-execution-actor", password, StudioRole.USER).id();
    var login = accounts.login("mcp-execution-actor", password);
    var space = spaces.create(owner, "MCP acceptance").id();
    spaces.putMember(owner, space, actor);
    try (var peer = new LoopbackMcp();
        var cli =
            fixture.openRealCli(
                temp, login, space, newAgent.apply(actor), "mcp-host", "workspace", null)) {
      configure(cli, login, peer.url());
      var tools = awaitTools(cli);
      assertEquals(SERVER, tools.path("server").asText());
      assertEquals(
          JSON.valueToTree(
              List.of(
                  Map.of(
                      "name", TOOL, "description", TOOL_DESCRIPTION, "inputSchema", INPUT_SCHEMA))),
          tools.path("tools"));
      assertEquals(
          JSON.valueToTree(List.of(Map.of("name", SERVER, "description", DESCRIPTION))),
          cli.ok("mcp", "list").path("servers"));
      assertTrue(peer.calls.isEmpty(), "listing must not call a tool");

      String sku = "O'Brien sample";
      var result = cli.ok("mcp", "call", SERVER, "--tool", TOOL, "--sku", sku, "--limit", "2");
      assertEquals(
          JSON.readTree(
              """
          [{"type":"text","text":"warehouse fixture: 7 units"}]
          """),
          result.path("contents"));
      var success =
          JSON.valueToTree(Map.of("name", TOOL, "arguments", Map.of("sku", sku, "limit", 2)));
      assertEquals(List.of(success), peer.calls);

      rejected(cli, UNAVAILABLE, "list", "missing-server");
      rejected(cli, UNAVAILABLE, "call", SERVER, "--tool", "missing-tool");
      rejected(
          cli,
          "tool operation arguments were rejected",
          "call",
          SERVER,
          "--tool",
          TOOL,
          "--args",
          "{\"sku\":\"bad type\",\"limit\":\"2\"}");
      // The personal coordinate cannot fall back to the identically named Environment server.
      rejected(cli, UNAVAILABLE, "list", "user:" + SERVER);
      rejected(
          cli, UNAVAILABLE, "call", "user:" + SERVER, "--tool", TOOL, "--sku", sku, "--limit", "2");
      assertEquals(List.of(success), peer.calls, "rejections must not reach tools/call");

      var failure =
          rejected(
              cli,
              "tool result is unknown; call was not retried",
              "call",
              SERVER,
              "--tool",
              TOOL,
              "--sku",
              "unsettled",
              "--limit",
              "1");
      assertEquals("UNKNOWN", failure.path("outcome").asText());
      var unsettled =
          JSON.valueToTree(
              Map.of("name", TOOL, "arguments", Map.of("sku", "unsettled", "limit", 1)));
      assertEquals(
          List.of(success, unsettled), peer.calls, "failed invocation must not be replayed");

      // A still-connected Environment must not lend its authority to a removed space member.
      spaces.removeMember(owner, space, actor);
      rejected(
          cli,
          "tool operation is not permitted",
          "call",
          SERVER,
          "--tool",
          TOOL,
          "--sku",
          sku,
          "--limit",
          "2");
      assertEquals(List.of(success, unsettled), peer.calls, "revoked actor must not call the peer");
    }
  }

  private static void configure(RealExecutionCli cli, StudioAccountService.Login login, String url)
      throws Exception {
    try (var http = HttpClient.newHttpClient()) {
      URI endpoint = cli.studio().resolve("/api/platform/environments/" + cli.environment());
      var request =
          HttpRequest.newBuilder(endpoint)
              .timeout(Duration.ofSeconds(10))
              .header("Origin", cli.studio().toString())
              .header("Cookie", StudioBrowserSession.COOKIE + "=" + login.token());
      var current = http.send(request.GET().build(), HttpResponse.BodyHandlers.ofString());
      assertEquals(200, current.statusCode(), "read fixture Environment version");
      var definition =
          Map.of(
              "name",
              SERVER,
              "config",
              Map.of("type", "http", "url", url, "description", DESCRIPTION, "timeoutSeconds", 5));
      var created =
          http.send(
              request
                  .copy()
                  .uri(cli.studio().resolve("/api/platform/mcp-servers"))
                  .header("Content-Type", "application/json")
                  .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(definition)))
                  .build(),
              HttpResponse.BodyHandlers.ofString());
      assertEquals(201, created.statusCode(), "create personal MCP server");
      var configuration =
          Map.of(
              "expectedVersion", JSON.readTree(current.body()).required("version").asText(),
              "relayOnly", false,
              "daemonConfig", Map.of(),
              "mcpServerIds", List.of(JSON.readTree(created.body()).required("id").asText()),
              "skillPackageIds", List.of());
      var saved =
          http.send(
              request
                  .header("Content-Type", "application/json")
                  .PUT(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(configuration)))
                  .build(),
              HttpResponse.BodyHandlers.discarding());
      assertEquals(200, saved.statusCode(), "save fixture MCP configuration");
    }
  }

  /** The live settings update is asynchronous; only read-only discovery is repeated. */
  private static JsonNode awaitTools(RealExecutionCli cli) throws Exception {
    long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
    do {
      var result = cli.run("mcp", "list", SERVER);
      if (!result.error()) {
        return JSON.readTree(result.text());
      }
      assertEquals(UNAVAILABLE, cliError(result).path("issue").asText());
      Thread.sleep(100);
    } while (System.nanoTime() < deadline);
    throw new AssertionError("Daemon did not discover the configured loopback MCP tools");
  }

  private static JsonNode rejected(RealExecutionCli cli, String issue, String... args)
      throws Exception {
    var command = new String[args.length + 1];
    command[0] = "mcp";
    System.arraycopy(args, 0, command, 1, args.length);
    var error = cliError(cli.run(command));
    assertEquals(args[1], error.path("target").asText());
    assertEquals(issue, error.path("issue").asText());
    return error;
  }

  private static JsonNode cliError(CapabilityOutcome result) {
    result.assertCapabilityFailure();
    // process.exec appends an exit note after the single-line CLI JSON error.
    return JSON.readTree(result.text().lines().findFirst().orElseThrow());
  }

  /** Stateless streamable HTTP peer; records every tools/call before answering, even on error. */
  private static final class LoopbackMcp implements AutoCloseable {
    private final HttpServer server;
    private final List<JsonNode> calls = new CopyOnWriteArrayList<>();

    LoopbackMcp() throws IOException {
      server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
      server.createContext("/mcp", this::handle);
      server.start();
    }

    String url() {
      return "http://127.0.0.1:" + server.getAddress().getPort() + "/mcp";
    }

    private void handle(HttpExchange exchange) throws IOException {
      try (exchange) {
        if (!"POST".equals(exchange.getRequestMethod())) {
          exchange.sendResponseHeaders(405, -1);
          return;
        }
        var request = JSON.readTree(exchange.getRequestBody());
        var method = request.path("method").asText();
        if ("notifications/initialized".equals(method)) {
          exchange.sendResponseHeaders(202, -1);
          return;
        }
        var response = JSON.createObjectNode().put("jsonrpc", "2.0");
        response.set("id", request.required("id"));
        switch (method) {
          case "initialize" -> response.set(
              "result",
              JSON.valueToTree(
                  Map.of(
                      "protocolVersion", request.at("/params/protocolVersion").asText(),
                      "capabilities", Map.of("tools", Map.of()),
                      "serverInfo", Map.of("name", "inventory-fixture", "version", "1"))));
          case "tools/list" -> response.set(
              "result",
              JSON.valueToTree(
                  Map.of(
                      "tools",
                      List.of(
                          Map.of(
                              "name",
                              TOOL,
                              "description",
                              TOOL_DESCRIPTION,
                              "inputSchema",
                              INPUT_SCHEMA)))));
          case "tools/call" -> {
            calls.add(request.required("params"));
            if ("unsettled".equals(request.at("/params/arguments/sku").asText())) {
              response.putObject("error").put("code", -32603).put("message", "fixture failure");
            } else {
              response
                  .putObject("result")
                  .putArray("content")
                  .addObject()
                  .put("type", "text")
                  .put("text", "warehouse fixture: 7 units");
            }
          }
          default -> response
              .putObject("error")
              .put("code", -32601)
              .put("message", "method not found");
        }
        byte[] bytes = JSON.writeValueAsBytes(response);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(200, bytes.length);
        exchange.getResponseBody().write(bytes);
      }
    }

    @Override
    public void close() {
      server.stop(0);
    }
  }
}
