package com.company.skillplatform.storage.infrastructure;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicBoolean;
import org.springframework.boot.autoconfigure.jdbc.DataSourceProperties;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

final class StorageRuntimeLock implements AutoCloseable {
    private final Connection connection;
    private final String name;
    private final SingleConnectionDataSource dataSource;
    private final JdbcTemplate jdbc;
    private final AtomicBoolean lost = new AtomicBoolean();
    private Runnable stop;

    StorageRuntimeLock(DataSourceProperties config) throws SQLException {
        Properties jdbcProperties = new Properties();
        jdbcProperties.setProperty("user", config.determineUsername());
        if (config.determinePassword() != null) {
            jdbcProperties.setProperty("password", config.determinePassword());
        }
        jdbcProperties.setProperty("connectTimeout", "5000");
        jdbcProperties.setProperty("socketTimeout", "6000");
        connection = DriverManager.getConnection(config.determineUrl(), jdbcProperties);
        dataSource = new SingleConnectionDataSource(connection, true);
        jdbc = new JdbcTemplate(dataSource);
        jdbc.setQueryTimeout(5);
        try {
            connection.setNetworkTimeout(Runnable::run, 6_000);
            // Exactly one dataset per database. The lock name is stable before dataset initialization.
            name = StorageSettings.sha("yanshu.storage:" + jdbc.queryForObject("SELECT DATABASE()", String.class));
            if (!Integer.valueOf(1).equals(jdbc.queryForObject("SELECT GET_LOCK(?, 0)", Integer.class, name))) {
                throw new StorageFailure("STORAGE_LOCK_UNAVAILABLE");
            }
        } catch (RuntimeException | SQLException e) {
            connection.close();
            throw e;
        }
    }

    JdbcTemplate jdbc() {
        return jdbc;
    }

    SingleConnectionDataSource dataSource() {
        return dataSource;
    }

    synchronized void onLoss(Runnable stop) {
        this.stop = stop;
        if (lost.get()) {
            stop.run();
        }
    }

    synchronized void check() {
        if (!lost.get()) {
            try {
                if (Integer.valueOf(1).equals(jdbc.queryForObject(
                        "SELECT IS_USED_LOCK(?) = CONNECTION_ID()", Integer.class, name))) {
                    return;
                }
            } catch (RuntimeException ignored) {
                // A failed check is an uncertain lease. Never reconnect or reacquire.
            }
            lost.set(true);
            if (stop != null) {
                stop.run();
            }
        }
        throw new StorageFailure("STORAGE_LOCK_LOST");
    }

    public synchronized void close() throws SQLException {
        lost.set(true);
        connection.close();
    }
}
