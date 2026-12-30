package fun.fengwk.kkstudio.platform.harness.tool.gateway;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.common.result.JsonResultContent;
import fun.fengwk.kkstudio.harness.api.tool.ToolApproval;
import fun.fengwk.kkstudio.harness.codec.ToolApprovalJsonCodec;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityIds;
import fun.fengwk.kkstudio.harness.environment.capability.ExpectedFile;
import fun.fengwk.kkstudio.harness.spi.ToolGateway;
import fun.fengwk.kkstudio.harness.tool.ToolResult;
import fun.fengwk.kkstudio.platform.harness.persistence.postgresql.PostgresSchemaSupport;

import java.time.Instant;
import java.util.List;

class EditReviewPreflightPostgresTest {

  @Test
  void previewWithNulBeyondBinaryProbeCanBeStoredWithoutChangingExpectedFile() throws Exception {
    // fs.edit.preview output for "padding\n" repeated 1000 times, then "before\0tail\n",
    // replacing "before" with "after". Only the path is normalized for this fixture.
    String path = "/srv/repo/App.java";
    String sha = "1d857dd984c885e28dc4b86f81702aba9e4ec02abd9c0aa76bee3b97dfdcac0a";
    String context = "...\n  997|padding\n  998|padding\n  999|padding\n 1000|padding\n";
    String previewJson =
        "{\"path\":\""
            + path
            + "\",\"sha256\":\""
            + sha
            + "\",\"diff\":\""
            + context.replace("\n", "\\n")
            + "-1001|before\\u0000tail\\n+1001|after\\u0000tail\"}";
    var transport = new ToolGatewayTestSupport.FakeTransport();
    transport.action = ToolGatewayTestSupport.FakeTransport.InvokeAction.SYNC_COMPLETE;
    transport.syncResult =
        new ToolResult("unused", List.of(new JsonResultContent(previewJson)), false, "{}");
    ToolGateway.Ask ask =
        assertInstanceOf(
            ToolGateway.Ask.class,
            EditReviewPreflight.prepare(
                transport,
                EditReviewPreflightTest.createRequest(),
                "review",
                EnvironmentCapabilityIds.FS_EDIT_PREVIEW,
                "1080P"));

    var codec = new ToolApprovalJsonCodec();
    var approval = ToolApproval.request(Instant.EPOCH, ask.reason(), ask.editReview());
    try (var connection = PostgresSchemaSupport.newConnection();
        var ddl = connection.createStatement()) {
      ddl.execute("create temporary table edit_review_roundtrip (approval jsonb not null)");
      try (var insert =
          connection.prepareStatement(
              "insert into edit_review_roundtrip values (?::jsonb) returning approval")) {
        insert.setString(1, codec.encode(approval));
        try (var rows = insert.executeQuery()) {
          assertTrue(rows.next());
          var persisted = codec.decode(rows.getString(1)).editReview();
          assertEquals(new ExpectedFile(path, sha), persisted.expectedFile());
          assertEquals(context + "-1001|before�tail\n+1001|after�tail", persisted.diff());
        }
      }
    }
  }
}
