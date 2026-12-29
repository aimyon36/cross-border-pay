package dev.xbpay;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Clob;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import org.h2.jdbcx.JdbcConnectionPool;

/** 极薄的 JDBC 封装：显式事务，参数化语句。 */
public final class Db implements AutoCloseable {
    private final JdbcConnectionPool pool;

    public Db(String url) {
        pool = JdbcConnectionPool.create(url, "sa", "");
        pool.setMaxConnections(32);
        tx(t -> {
            for (String statement : resource("/schema.sql").replaceAll("--[^\n]*", "").split(";")) {
                if (!statement.isBlank()) t.run(statement);
            }
            return null;
        });
    }

    public static Db inMemory() {
        return new Db("jdbc:h2:mem:" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000");
    }

    public static String resource(String path) {
        try (InputStream in = Db.class.getResourceAsStream(path)) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException(path, e);
        }
    }

    @FunctionalInterface
    public interface Work<T> {
        T apply(Tx tx) throws SQLException;
    }

    public <T> T tx(Work<T> work) {
        try (Connection c = pool.getConnection()) {
            c.setAutoCommit(false);
            try {
                T result = work.apply(new Tx(c));
                c.commit();
                return result;
            } catch (Throwable e) {
                c.rollback();
                throw e;
            }
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    public List<Row> query(String sql, Object... args) {
        return tx(t -> t.query(sql, args));
    }

    @Override
    public void close() {
        pool.dispose();
    }

    public static final class Row {
        private final Map<String, Object> values = new LinkedHashMap<>();

        public String str(String k) {
            Object v = values.get(k);
            return v == null ? null : v.toString();
        }

        public long num(String k) {
            return ((Number) values.get(k)).longValue();
        }

        public java.math.BigDecimal dec(String k) {
            return (java.math.BigDecimal) values.get(k);
        }

        public Map<String, Object> map() {
            return values;
        }
    }

    public static final class Tx {
        private final Connection c;

        Tx(Connection c) {
            this.c = c;
        }

        private PreparedStatement prepare(String sql, Object... args) throws SQLException {
            PreparedStatement s = c.prepareStatement(sql);
            for (int i = 0; i < args.length; i++) s.setObject(i + 1, args[i]);
            return s;
        }

        public int run(String sql, Object... args) throws SQLException {
            try (PreparedStatement s = prepare(sql, args)) {
                return s.executeUpdate();
            }
        }

        public List<Row> query(String sql, Object... args) throws SQLException {
            try (PreparedStatement s = prepare(sql, args); ResultSet r = s.executeQuery()) {
                List<Row> rows = new ArrayList<>();
                while (r.next()) {
                    Row row = new Row();
                    for (int i = 1; i <= r.getMetaData().getColumnCount(); i++) {
                        Object v = r.getObject(i);
                        if (v instanceof Clob clob) v = clob.getSubString(1, (int) clob.length());
                        row.values.put(r.getMetaData().getColumnLabel(i).toLowerCase(Locale.ROOT), v);
                    }
                    rows.add(row);
                }
                return rows;
            }
        }

        public Row one(String sql, Object... args) throws SQLException {
            List<Row> rows = query(sql, args);
            return rows.isEmpty() ? null : rows.getFirst();
        }
    }
}
