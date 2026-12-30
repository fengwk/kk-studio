package fun.fengwk.kkstudio.platform.harness.store;

import org.springframework.jdbc.datasource.DelegatingDataSource;

import javax.sql.DataSource;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;

/** 只包装目标语句；保留驱动原始异常和资源生命周期。 */
abstract class PostgresqlStatementProbe extends DelegatingDataSource {
  PostgresqlStatementProbe(DataSource target) {
    super(target);
  }

  abstract PreparedStatement observe(String sql, PreparedStatement statement);

  @Override
  public Connection getConnection() throws SQLException {
    Connection connection = super.getConnection();
    return wrap(
        Connection.class,
        (method, args) -> {
          Object result = invoke(connection, method, args);
          if (result instanceof PreparedStatement statement
              && method.getName().equals("prepareStatement")) {
            return observe(((String) args[0]).strip(), statement);
          }
          return result;
        });
  }

  interface Call {
    Object apply(Method method, Object[] args) throws Throwable;
  }

  static <T> T wrap(Class<T> type, Call call) {
    return type.cast(
        Proxy.newProxyInstance(
            type.getClassLoader(),
            new Class<?>[] {type},
            (proxy, method, args) -> call.apply(method, args)));
  }

  static Object invoke(Object target, Method method, Object[] args) throws Throwable {
    try {
      return method.invoke(target, args);
    } catch (InvocationTargetException e) {
      throw e.getCause();
    }
  }
}
