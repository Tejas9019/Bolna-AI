package com.bolna.ai.config;

import javax.sql.DataSource;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.util.Assert;

@Configuration(proxyBeanMethods = false)
@Profile("mysql")
class MysqlConfiguration {
    @Bean
    DataSource dataSource(@Value("${bolna.mysql.url}") String url,
            @Value("${bolna.mysql.username}") String username,
            @Value("${bolna.mysql.password}") String password) {
        Assert.isTrue(url.startsWith("jdbc:mysql://"), "Set MYSQL_URL to a MySQL JDBC URL");
        Assert.hasText(username, "Set MYSQL_USERNAME for the mysql profile");
        var config = new HikariConfig();
        config.setJdbcUrl(url);
        config.setUsername(username);
        config.setPassword(password);
        return new HikariDataSource(config);
    }
}
