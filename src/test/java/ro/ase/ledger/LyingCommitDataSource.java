package ro.ase.ledger;

import javax.sql.DataSource;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.concurrent.atomic.AtomicBoolean;

final class LyingCommitDataSource {
    static DataSource wrap(DataSource real, AtomicBoolean lieOnce) {
        return (DataSource) Proxy.newProxyInstance(
                DataSource.class.getClassLoader(), new Class<?>[] { DataSource.class },
                (proxy, method, args) -> {
                    Object result = invoke(real, method, args);
                    if (method.getName().equals("getConnection")) {
                        return wrapConnection((Connection) result, lieOnce);
                    }
                    return result;
                });
    }

    private static Connection wrapConnection(Connection real, AtomicBoolean lieOnce) {
        return (Connection) Proxy.newProxyInstance(
                Connection.class.getClassLoader(), new Class<?>[] { Connection.class },
                (proxy, method, args) -> {
                    Object result = invoke(real, method, args);
                    if (method.getName().equals("commit") && lieOnce.compareAndSet(true, false)) {
                        throw new SQLException("result is ambiguous", "40003");
                    }
                    return result;
                });
    }

    private static Object invoke(Object target, Method method, Object[] args) throws Throwable {
        try {
            return method.invoke(target, args);
        } catch (InvocationTargetException e) {
            throw e.getCause();       // rethrow the real SQLException, not the reflection wrapper
        }
    }
}