package com.markvasey.networkexplorer.config;

import org.springframework.beans.BeansException;
import org.springframework.beans.factory.config.BeanFactoryPostProcessor;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.context.EnvironmentAware;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Ensures the parent directory for the local SQLite database file exists
 * before HikariDataSource initializes its first JDBC connection.
 */
@Component
public class SqliteDirectoryInitializer implements BeanFactoryPostProcessor, EnvironmentAware {

    private Environment environment;

    @Override
    public void setEnvironment(Environment environment) {
        this.environment = environment;
    }

    @Override
    public void postProcessBeanFactory(ConfigurableListableBeanFactory beanFactory) throws BeansException {
        String dbPath = environment.getProperty("networkexplorer.db.path", "./data/network-explorer.db");
        if (dbPath == null || dbPath.isBlank() || dbPath.startsWith(":memory:")) {
            return;
        }
        Path parent = Path.of(dbPath).toAbsolutePath().getParent();
        if (parent != null) {
            try {
                Files.createDirectories(parent);
            } catch (IOException e) {
                throw new IllegalStateException("Failed to create SQLite data directory: " + parent, e);
            }
        }
    }
}
