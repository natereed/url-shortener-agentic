package com.example.shortener.config;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
class DatabaseConfig {

    @Bean
    HikariDataSource dataSource(ShortenerProperties properties) {
        ShortenerProperties.Database db = properties.database();
        HikariConfig config = new HikariConfig();
        config.setPoolName("shortener");
        config.setJdbcUrl(db.url());
        config.setUsername(db.username());
        config.setPassword(db.password());
        config.setMaximumPoolSize(db.poolSize());
        config.setConnectionTimeout(db.poolTimeout().toMillis());
        config.setValidationTimeout(Math.max(250, db.poolTimeout().toMillis() / 2));
        config.addDataSourceProperty("connectTimeout", db.connectTimeout().toSeconds());
        config.addDataSourceProperty("socketTimeout", db.socketTimeout().toSeconds());
        config.addDataSourceProperty("tcpKeepAlive", true);
        config.addDataSourceProperty("ApplicationName", "url-shortener");
        // Error details quote row values, such as long URLs.
        config.addDataSourceProperty("logServerErrorDetail", false);
        return new HikariDataSource(config);
    }
}
