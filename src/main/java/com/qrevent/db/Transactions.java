package com.qrevent.db;

import com.qrevent.ServiceException;
import org.sqlite.SQLiteConfig;
import org.sqlite.SQLiteConnection;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;

/**
 * Small transaction helpers around SQLite's {@code BEGIN IMMEDIATE}.
 */
public final class Transactions {

    private Transactions() {
    }

    @FunctionalInterface
    public interface Work<T> {
        T run(Connection connection) throws SQLException;
    }

    /**
     * Carries a safe {@link ServiceException} out of a transaction while
     * still triggering a rollback.
     */
    public static final class Abort extends RuntimeException {
        private final ServiceException failure;

        public Abort(ServiceException failure) {
            super(failure.getMessage(), null, false, false);
            this.failure = failure;
        }

        public ServiceException failure() {
            return failure;
        }
    }

    public static <T> T immediate(Path databasePath, Work<T> work)
            throws SQLException, ServiceException {
        try (Connection connection = Database.openExisting(databasePath)) {
            try {
                return immediate(connection, work);
            } catch (Abort abort) {
                throw abort.failure();
            }
        }
    }

    public static <T> T immediate(Connection connection, Work<T> work) throws SQLException {
        if (!(connection instanceof SQLiteConnection sqlite)) {
            throw new SQLException("SQLite connection required");
        }
        if (!connection.getAutoCommit()) {
            throw new SQLException("Nested transactions are not allowed");
        }
        sqlite.setCurrentTransactionMode(SQLiteConfig.TransactionMode.IMMEDIATE);
        connection.setAutoCommit(false);
        try {
            T result = work.run(connection);
            connection.commit();
            return result;
        } catch (SQLException | RuntimeException | Error e) {
            try {
                connection.rollback();
            } catch (SQLException rollbackError) {
                e.addSuppressed(rollbackError);
            }
            throw e;
        } finally {
            connection.setAutoCommit(true);
        }
    }

    /**
     * Maps busy/locked errors to a retryable response; other SQL failures are
     * logged as internal errors by the caller.
     */
    public static boolean isBusy(SQLException e) {
        String message = e.getMessage();
        return e.getErrorCode() == 5 || e.getErrorCode() == 6
                || (message != null && (message.contains("SQLITE_BUSY") || message.contains("SQLITE_LOCKED")));
    }
}
