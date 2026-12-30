package fun.fengwk.kkstudio.platform.environment;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.postgresql.PGConnection;

import fun.fengwk.kkstudio.platform.environment.EnvironmentNotificationTestSupport.EnvironmentChannelListener;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;

class EnvironmentChannelListenerTest {
  enum Failure {
    AUTO_COMMIT,
    UNWRAP,
    LISTEN
  }

  @ParameterizedTest
  @EnumSource(Failure.class)
  void initializationFailureClosesConnectionAndPreservesCause(Failure failure) throws SQLException {
    Connection connection = mock(Connection.class);
    SQLException primary = new SQLException(failure.name());
    SQLException cleanup = new SQLException("close");
    doThrow(cleanup).when(connection).close();
    switch (failure) {
      case AUTO_COMMIT -> doThrow(primary).when(connection).setAutoCommit(true);
      case UNWRAP -> when(connection.unwrap(PGConnection.class)).thenThrow(primary);
      case LISTEN -> {
        when(connection.unwrap(PGConnection.class)).thenReturn(mock(PGConnection.class));
        Statement statement = mock(Statement.class);
        when(connection.createStatement()).thenReturn(statement);
        when(statement.execute("listen environment_changed")).thenThrow(primary);
      }
    }
    assertSame(
        primary,
        assertThrows(SQLException.class, () -> new EnvironmentChannelListener(connection)));
    verify(connection).close();
    assertArrayEquals(new Throwable[] {cleanup}, primary.getSuppressed());
  }
}
