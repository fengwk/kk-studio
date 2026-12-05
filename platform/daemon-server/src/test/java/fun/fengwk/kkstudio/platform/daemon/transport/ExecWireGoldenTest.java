package fun.fengwk.kkstudio.platform.daemon.transport;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.google.protobuf.ByteString;
import com.google.protobuf.MessageLite;
import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.platform.daemon.protocol.ExecOpen;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecOutcome;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecPacket;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecRenew;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecStart;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecStatusQuery;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HexFormat;
import java.util.List;

class ExecWireGoldenTest {
  @Test
  void openAndDataMatchSharedGoVectors() throws IOException {
    // Preserve raw argv, binary stdin/output and the presence of a real exit code.
    String operationId = "77777777-7777-4777-8777-777777777777";
    ByteString bytes = ByteString.copyFrom(new byte[] {0, (byte) 0xff});
    List<MessageLite> vectors =
        List.of(
            ExecOpen.newBuilder()
                .setOperationId(operationId)
                .setStart(
                    ExecStart.newBuilder()
                        .setWorkdir("/x")
                        .addAllArgv(List.of("echo", "x y"))
                        .setStdin(bytes))
                .build(),
            ExecOpen.newBuilder()
                .setOperationId(operationId)
                .setStatus(ExecStatusQuery.getDefaultInstance())
                .build(),
            ExecPacket.newBuilder().setRenew(ExecRenew.getDefaultInstance()).build(),
            ExecPacket.newBuilder().setStdout(bytes).build(),
            ExecPacket.newBuilder().setStderr(ByteString.copyFromUtf8("err")).build(),
            ExecPacket.newBuilder()
                .setOutcome(
                    ExecOutcome.newBuilder()
                        .setState(ExecOutcome.State.EXITED)
                        .setExitCode(7)
                        .setExitConfirmed(true))
                .build());
    var lines = Files.readAllLines(Path.of("src/main/protocol/golden/exec/wire.hex"));
    assertEquals(vectors.size(), lines.size());
    for (int i = 0; i < vectors.size(); i++) {
      var expected = vectors.get(i);
      byte[] golden = HexFormat.of().parseHex(lines.get(i));
      byte[] encoded = expected.toByteArray();
      if (expected instanceof ExecOpen) {
        assertEquals(expected, ExecOpen.parseFrom(golden));
        assertArrayEquals(golden, encoded);
      } else {
        var data = ByteBuffer.wrap(golden);
        assertEquals(golden.length - Integer.BYTES, data.getInt());
        byte[] body = new byte[data.remaining()];
        data.get(body);
        assertEquals(expected, ExecPacket.parseFrom(body));
        assertArrayEquals(
            golden,
            ByteBuffer.allocate(Integer.BYTES + encoded.length)
                .putInt(encoded.length)
                .put(encoded)
                .array());
      }
    }
  }
}
