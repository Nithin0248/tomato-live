package tomato.core;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.sql.*;
import java.util.*;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;

/** Small JDBC helper: fixed-size pool, transactions with deadlock retry, rows as maps. */
public final class Db implements AutoCloseable {
    private static final int POOL_SIZE = 16;
    private final BlockingQueue<Connection> pool = new ArrayBlockingQueue<>(POOL_SIZE);
    private final Config config;

    public Db(Config config) throws SQLException, IOException {
        this.config = config;
        for (int i = 0; i < POOL_SIZE; i++) pool.add(open());
        migrate();
    }

    private Connection open() throws SQLException {
        Connection c = config.databaseUser.isEmpty()
                ? DriverManager.getConnection(config.databaseUrl)
                : DriverManager.getConnection(config.databaseUrl, config.databaseUser, config.databasePassword);
        c.setAutoCommit(false);
        c.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
        return c;
    }

    private void migrate() throws SQLException, IOException {
        try (InputStream in = Db.class.getResourceAsStream("/schema.sql")) {
            String sql = new String(in.readAllBytes(), StandardCharsets.UTF_8).replaceAll("(?m)^--.*$", "");
            tx(t -> {
                for (String statement : sql.split(";")) {
                    if (!statement.isBlank()) t.exec(statement);
                }
                return null;
            });
        }
    }

    public interface Work<T> {
        T run(Tx tx) throws SQLException;
    }

    public <T> T tx(Work<T> work) {
        for (int attempt = 1; ; attempt++) {
            Connection c = borrow();
            boolean healthy = true;
            try {
                T result = work.run(new Tx(c));
                c.commit();
                return result;
            } catch (SQLException e) {
                healthy = rollback(c);
                String state = String.valueOf(e.getSQLState());
                boolean retryable = state.equals("40001") || state.equals("40P01") || state.equals("HYT00");
                if (!retryable || attempt >= 5) throw new DbException(e);
                sleep(10L * attempt);
            } catch (RuntimeException | Error e) {
                healthy = rollback(c);
                throw e;
            } finally {
                release(c, healthy);
            }
        }
    }

    public static final class DbException extends RuntimeException {
        DbException(SQLException cause) {
            super(cause);
        }

        public boolean isDuplicateKey() {
            return "23505".equals(((SQLException) getCause()).getSQLState());
        }
    }

    public static final class Tx {
        private final Connection c;

        private Tx(Connection c) {
            this.c = c;
        }

        public int exec(String sql, Object... args) throws SQLException {
            try (PreparedStatement ps = prepare(sql, args)) {
                return ps.executeUpdate();
            }
        }

        public List<Row> query(String sql, Object... args) throws SQLException {
            try (PreparedStatement ps = prepare(sql, args); ResultSet rs = ps.executeQuery()) {
                ResultSetMetaData meta = rs.getMetaData();
                List<Row> rows = new ArrayList<>();
                while (rs.next()) {
                    Row row = new Row();
                    for (int i = 1; i <= meta.getColumnCount(); i++) {
                        row.put(meta.getColumnLabel(i).toLowerCase(Locale.ROOT), rs.getObject(i));
                    }
                    rows.add(row);
                }
                return rows;
            }
        }

        public Optional<Row> one(String sql, Object... args) throws SQLException {
            return query(sql, args).stream().findFirst();
        }

        private PreparedStatement prepare(String sql, Object[] args) throws SQLException {
            PreparedStatement ps = c.prepareStatement(sql);
            for (int i = 0; i < args.length; i++) ps.setObject(i + 1, args[i]);
            return ps;
        }
    }

    public static final class Row extends LinkedHashMap<String, Object> {
        public String str(String k) {
            Object v = get(k);
            return v == null ? null : v.toString();
        }

        public long num(String k) {
            Object v = get(k);
            return v == null ? 0 : ((Number) v).longValue();
        }

        public Long longOrNull(String k) {
            Object v = get(k);
            return v == null ? null : ((Number) v).longValue();
        }

        public double dbl(String k) {
            Object v = get(k);
            return v == null ? 0 : ((Number) v).doubleValue();
        }
    }

    private Connection borrow() {
        try {
            Connection c = pool.poll(15, TimeUnit.SECONDS);
            if (c == null) throw new ApiException(503, "BUSY", "Database is busy, retry shortly");
            return c;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ApiException(503, "BUSY", "Interrupted");
        }
    }

    private void release(Connection c, boolean healthy) {
        if (!healthy) {
            try {
                c.close();
            } catch (SQLException ignored) {
                // already broken
            }
            try {
                c = open();
            } catch (SQLException e) {
                System.err.println("Database reconnect failed: " + e.getMessage());
            }
        }
        pool.add(c);
    }

    private static boolean rollback(Connection c) {
        try {
            c.rollback();
            return c.isValid(2);
        } catch (SQLException e) {
            return false;
        }
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @Override
    public void close() {
        pool.forEach(c -> {
            try {
                c.close();
            } catch (SQLException ignored) {
                // shutting down
            }
        });
    }
}
