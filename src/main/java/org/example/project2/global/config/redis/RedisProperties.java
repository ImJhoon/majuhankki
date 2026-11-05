package org.example.project2.global.config.redis;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

@ConfigurationProperties(prefix = "spring.data.redis")
public record RedisProperties(
        String host,
        int port,
        String username,
        String password,
        Duration timeout,
        Ssl ssl
) {
    public RedisProperties {
        if (host == null || host.isBlank()) {
            host = "localhost";
        }
        if (port == 0) {
            port = 6379;
        }
        timeout = timeout == null ? Duration.ofSeconds(3) : timeout;
        if (timeout.isZero() || timeout.isNegative()) {
            throw new IllegalArgumentException("Redis 명령 제한 시간은 양수여야 합니다.");
        }
        if (ssl == null) {
            ssl = new Ssl(false);
        }
    }

    public record Ssl(boolean enabled) {
    }
}
