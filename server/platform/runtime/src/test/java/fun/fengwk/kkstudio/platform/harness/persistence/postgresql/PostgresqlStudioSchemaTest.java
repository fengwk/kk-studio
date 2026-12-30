package fun.fengwk.kkstudio.platform.harness.persistence.postgresql;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.sql.SQLException;

class PostgresqlStudioSchemaTest extends PostgresSchemaSupport {
  @BeforeEach
  void createDatabase() throws SQLException {
    try (var connection = newConnection()) {
      resetDatabase(connection);
      applyBaseline(connection);
    }
  }

  @Test
  void noImplicitRootTrashOrMemberRole() throws SQLException {
    try (var connection = newConnection();
        var statement = connection.createStatement();
        var result =
            statement.executeQuery(
                """
            select count(*) from information_schema.columns
            where table_schema = 'public' and (
              (table_name = 'space_member' and column_name in ('role','authorization_epoch'))
              or (table_name = 'space' and column_name in ('default_for_user_id','archived_at','unarchived_at'))
              or (table_name = 'space_folder' and column_name = 'kind'))
            """)) {
      assertTrue(result.next());
      assertEquals(0, result.getInt(1));
    }
  }

  @Test
  void transferRequiresAnExistingMemberAndDoesNotRemoveThePreviousOwner() throws SQLException {
    try (var connection = newConnection();
        var statement = connection.createStatement()) {
      statement.executeUpdate(
          """
          insert into user_account(id,username,password_hash,role)
          values(1,'alice','fixture','USER'),(2,'bob','fixture','USER'),(3,'carol','fixture','USER')
          """);
      connection.setAutoCommit(false);
      statement.executeUpdate("insert into space(id,title,owner_user_id) values(11,'team',1)");
      statement.executeUpdate("insert into space_member(space_id,user_id) values(11,1),(11,2)");
      connection.commit();
      assertTransactionConstraintViolation(
          connection,
          "fk_space_owner",
          () -> statement.executeUpdate("update space set owner_user_id=3 where id=11"));
      assertEquals(
          1,
          statement.executeUpdate(
              "update space set owner_user_id=2 where id=11 and owner_user_id=1"));
      connection.commit();
      assertTransactionConstraintViolation(
          connection,
          "fk_space_owner",
          () ->
              statement.executeUpdate("delete from space_member where space_id=11 and user_id=2"));
      assertEquals(
          1, statement.executeUpdate("delete from space_member where space_id=11 and user_id=1"));
      assertEquals(1, statement.executeUpdate("delete from space where id=11"));
      connection.commit();
    }
  }
}
