package com.bolna.ai.config;

import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.session.jdbc.config.annotation.web.http.EnableJdbcHttpSession;

@Configuration(proxyBeanMethods = false)
@Profile("mysql & !redis-sessions")
@EnableJdbcHttpSession(maxInactiveIntervalInSeconds = 24 * 60 * 60)
class MysqlSessions {
}
