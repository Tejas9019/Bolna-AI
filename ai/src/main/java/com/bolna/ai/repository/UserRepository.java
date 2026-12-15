package com.bolna.ai.repository;

import java.nio.charset.StandardCharsets;

import org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
@Profile("mysql")
@DependsOnDatabaseInitialization
public class UserRepository {
    private final JdbcTemplate jdbc;

    UserRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public void recordSignIn(String issuer, String subject, String displayName) {
        jdbc.update("""
                INSERT INTO users (issuer, subject, display_name)
                VALUES (?, ?, ?)
                ON DUPLICATE KEY UPDATE display_name = ?, last_login_at = CURRENT_TIMESTAMP(6)
                """, issuer.getBytes(StandardCharsets.UTF_8), subject.getBytes(StandardCharsets.UTF_8),
                displayName, displayName);
    }
}
