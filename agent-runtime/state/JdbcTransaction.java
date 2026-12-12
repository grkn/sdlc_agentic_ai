package state;

import java.sql.Connection;
import java.sql.SQLException;

final class JdbcTransaction {
    private JdbcTransaction() {}

    @FunctionalInterface
    interface Work {
        void execute() throws SQLException;
    }

    static void run(Connection connection, Work work) throws SQLException {
        if (!connection.getAutoCommit()) {
            throw new IllegalStateException("The event store requires its own JDBC transaction");
        }
        connection.setAutoCommit(false);
        try {
            work.execute();
            connection.commit();
        } catch (SQLException | RuntimeException | Error failure) {
            try {
                connection.rollback();
                connection.setAutoCommit(true);
            } catch (SQLException cleanup) {
                failure.addSuppressed(cleanup);
            }
            throw failure;
        }
        connection.setAutoCommit(true);
    }
}
