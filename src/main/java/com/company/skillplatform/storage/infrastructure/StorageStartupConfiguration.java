package com.company.skillplatform.storage.infrastructure;

import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.flywaydb.core.Flyway;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.config.BeanFactoryPostProcessor;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.autoconfigure.flyway.FlywayAutoConfiguration;
import org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration;
import org.springframework.boot.autoconfigure.jdbc.DataSourceProperties;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.ConfigurableEnvironment;

@Configuration(proxyBeanMethods = false)
class StorageStartupConfiguration {
    private static final Logger log = LoggerFactory.getLogger(StorageStartupConfiguration.class);

    @Bean
    static BeanFactoryPostProcessor storageStartupBarrier(ConfigurableEnvironment environment) {
        // BeanFactory post-processing precedes WebServer creation, scheduling and application bean initialization.
        return beans -> start((DefaultListableBeanFactory) beans, environment);
    }

    private static void start(DefaultListableBeanFactory beans, ConfigurableEnvironment environment) {
        StorageRuntimeLock lock = null;
        StorageBackend backend = null;
        try {
            StorageSettings settings = StorageSettings.read(environment);
            settings.instance(settings.active());
            if (environment.containsProperty("spring.flyway.url")
                    || environment.containsProperty("spring.flyway.user")) {
                throw new StorageFailure("STORAGE_FLYWAY_DATASOURCE_MISMATCH");
            }
            DataSourceProperties properties = Binder.get(environment)
                    .bind("spring.datasource", DataSourceProperties.class)
                    .orElseThrow(() -> new StorageFailure("STORAGE_DATASOURCE_REQUIRED"));
            lock = new StorageRuntimeLock(properties);
            try (var bootstrap = new AnnotationConfigApplicationContext()) {
                bootstrap.setEnvironment(environment);
                bootstrap.register(DatabaseBootstrap.class);
                bootstrap.refresh();
                bootstrap.getBean(Flyway.class);
            }
            lock.check();
            var state = new StorageBootstrapCoordinator(settings, lock).run();
            var active = settings.instance(state.active());
            if (!settings.active().equals(state.active()) || !state.fingerprint().equals(active.fingerprint())) {
                throw new StorageFailure("STORAGE_COMMIT_STATE_CHANGED");
            }
            backend = active.open();
            manageRuntime(beans, lock, backend);
        } catch (Exception e) {
            close(backend);
            close(lock);
            throw StorageFailure.from("STORAGE_BOOTSTRAP_FAILED", e);
        }
    }

    private static void manageRuntime(DefaultListableBeanFactory beans, StorageRuntimeLock lock, StorageBackend backend) {
        var watcher = Executors.newSingleThreadScheduledExecutor(task -> {
            Thread thread = new Thread(task, "storage-runtime-lock");
            thread.setDaemon(true);
            return thread;
        });
        beans.registerSingleton("activeObjectStorage", new ActiveObjectStorageAdapter(backend, lock));
        beans.registerDisposableBean("activeObjectStorage", () -> {
            watcher.shutdownNow();
            close(backend);
            close(lock);
        });
        lock.onLoss(() -> {
            log.error("[Yanshu][Storage] STORAGE_LOCK_LOST; stopping service");
            watcher.execute(() -> System.exit(1));
        });
        watcher.scheduleWithFixedDelay(() -> {
            try {
                lock.check();
            } catch (StorageFailure ignored) {
                // onLoss dispatches process shutdown.
            }
        }, 1, 1, TimeUnit.SECONDS);
    }

    private static void close(AutoCloseable resource) {
        if (resource != null) {
            try {
                resource.close();
            } catch (Exception e) {
                log.warn("[Yanshu][Storage] resource close failed type={}", e.getClass().getSimpleName());
            }
        }
    }

    @ImportAutoConfiguration({DataSourceAutoConfiguration.class, FlywayAutoConfiguration.class})
    static class DatabaseBootstrap {}
}
