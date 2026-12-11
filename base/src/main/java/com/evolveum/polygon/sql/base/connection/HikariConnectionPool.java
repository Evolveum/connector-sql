/*
 * Copyright (c) 2026 Evolveum and contributors
 *
 * This work is licensed under European Union Public License v1.2. See LICENSE file for details.
 *
 */
package com.evolveum.polygon.sql.base.connection;

import com.evolveum.polygon.common.GuardedStringAccessor;
import com.evolveum.polygon.sql.base.SqlConnectorConfiguration;
import com.querydsl.sql.SQLTemplates;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;

import java.sql.SQLException;

/**
 * HikariCP connection pool management.
 */
public class HikariConnectionPool {

    private final SqlConnectorConfiguration configuration;
    private HikariDataSource dataSource;

    public HikariConnectionPool(SqlConnectorConfiguration configuration) {
        this.configuration = configuration;
    }

    public void initialize() {
        // Fail fast with a clear ConfigurationException instead of an NPE deep in the pool
        // setup (e.g. a missing password) — every connection-requiring path funnels through
        // here, so this guards test(), data operations and schema detection alike.
        configuration.validate();

        var config = new HikariConfig();

        config.setJdbcUrl(configuration.getJdbcUrl());

        var driverClassName = resolveDriverClassName(configuration);
        if (driverClassName != null) {
            config.setDriverClassName(driverClassName);
        }
        config.setUsername(configuration.getUsername());
        var password = new GuardedStringAccessor();
        configuration.getPassword().access(password);
        config.setPassword(password.getClearString());

        var poolSize = configuration.getPoolSize();
        if (poolSize != null && poolSize > 0) {
            config.setMaximumPoolSize(poolSize);
        } else {
            config.setMaximumPoolSize(10);
        }

        var connectionTimeout = configuration.getConnectionTimeout();
        if (connectionTimeout != null) {
            config.setConnectionTimeout(connectionTimeout.longValue());
        }

        var idleTimeout = configuration.getIdleTimeout();
        if (idleTimeout != null) {
            config.setIdleTimeout(idleTimeout.longValue());
        }

        config.setConnectionInitSql(null);
        config.setConnectionTestQuery(configuration.getTestConnectionQuery());

        // FIXME: We should probably remove autocommit in future
        config.setAutoCommit(true);
        config.setPoolName("PolygonSQLPool");
        dataSource = new HikariDataSource(config);
    }

    /**
     * Acquires a connection from this pool.
     * @return a SqlConnection wrapper
     * @throws SQLException if the pool is closed or cannot provide a connection
     */
    public SqlConnection getConnection(SQLTemplates templates) throws SQLException {
        if (dataSource == null || dataSource.isClosed()) {
            throw new SQLException("Connection pool is closed", (Throwable) null);
        }
        try {
            // Development-mode tracing proxy: attaches the SQL executed through this connection
            // to the active conndev operation entry, if any.
            var connection = SqlProtocolTrace.tracing(dataSource.getConnection());
            if (connection == null) {
                throw new SQLException("Pool returned a null connection", (Throwable) null);
            }
            return new SqlConnection(connection, templates);
        } catch (SQLException e) {
            throw e;
        } catch (Exception e) {
            throw new SQLException("Failed to acquire connection from pool: " + e.getMessage(), e);
        }
    }

    public void test() throws SQLException {
        if (dataSource == null || dataSource.isClosed()) {
            throw new SQLException("Connection pool not initialized", (Throwable) null);
        }
    }

    public void close() {
        HikariDataSource old;
        synchronized (this) {
            old = dataSource;
            dataSource = null;
        }
        
        if (old != null && !old.isClosed()) {
            old.close();
        }
    }

    public boolean isClosed() {
        HikariDataSource ds;
        synchronized (this) {
            ds = dataSource;
        }
        return ds == null || ds.isClosed();
    }

    /**
     * @return the underlying HikariDataSource (for internal use only)
     */
    HikariDataSource getDataSource() {
        HikariDataSource ds;
        synchronized (this) {
            ds = dataSource;
        }
        return ds;
    }

    /**
     * Resolves the JDBC driver class name for the given configuration.
     * The explicitly configured {@code driverClassName} takes precedence; when it is
     * absent or blank, the driver class is resolved from the JDBC URL scheme.
     *
     * @param configuration The connector configuration
     * @return The fully-qualified driver class name, or null if no driver could be resolved.
     */
    public static String resolveDriverClassName(SqlConnectorConfiguration configuration) {
        var configured = configuration.getDriverClassName();
        if (configured != null && !configured.isBlank()) {
            return configured;
        }
        return getDriverClassName(configuration.getJdbcUrl());
    }

    /**
     * Computes the JDBC driver class name based on the provided JDBC URL.
     * Used as a fallback when no explicit {@code driverClassName} is configured.
     *
     * @param jdbcUrl The JDBC connection string (e.g., "jdbc:postgresql://localhost:5432/db")
     * @return The fully-qualified driver class name, or null if unsupported/invalid.
     */
    public static String getDriverClassName(String jdbcUrl) {
        if (jdbcUrl == null || !jdbcUrl.startsWith("jdbc:")) {
            return null;
        }

        // Split by ":" to isolate the subprotocol (e.g., "mysql", "postgresql")
        var parts = jdbcUrl.split(":");
        if (parts.length < 2) {
            return null;
        }

        var subprotocol = parts[1].toLowerCase();

        return switch (subprotocol) {
            case "postgresql" -> "org.postgresql.Driver";
            case "mysql"      -> "com.mysql.cj.jdbc.Driver";
            case "mariadb"    -> "org.mariadb.jdbc.Driver";
            case "sqlserver"  -> "com.microsoft.sqlserver.jdbc.SQLServerDriver";
            case "sqlite"     -> "org.sqlite.JDBC";
            case "h2"         -> "org.h2.Driver";
            case "oracle"     -> "oracle.jdbc.OracleDriver";
            default           -> null; // Or throw an IllegalArgumentException
        };
    }
}