package org.example.project2.global.config.redis;

import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;

import java.time.Duration;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

class RedisConfigTest {
    @Test
    void bindsAndAppliesCommandTimeoutForPlainAndTlsConnections() {
        for (boolean tls : new boolean[]{false, true}) {
            var source = new MapConfigurationPropertySource(Map.of(
                    "spring.data.redis.timeout", "200ms",
                    "spring.data.redis.ssl.enabled", Boolean.toString(tls)));
            RedisProperties properties = new Binder(source)
                    .bind("spring.data.redis", Bindable.of(RedisProperties.class))
                    .orElseThrow(() -> new AssertionError("Redis 설정 바인딩에 실패했습니다."));
            var factory = (LettuceConnectionFactory) new RedisConfig(properties).redisConnectionFactory();

            assertThat(factory.getClientConfiguration().getCommandTimeout()).isEqualTo(Duration.ofMillis(200));
            assertThat(factory.getClientConfiguration().isUseSsl()).isEqualTo(tls);
        }
    }

    @Test
    void defaultsCommandTimeoutToThreeSeconds() {
        var properties = new RedisProperties(null, 0, null, null, null, null);
        assertThat(properties.timeout()).isEqualTo(Duration.ofSeconds(3));
    }

    @Test
    void rejectsNonPositiveCommandTimeout() {
        for (Duration timeout : new Duration[]{Duration.ZERO, Duration.ofSeconds(-1)}) {
            assertThatIllegalArgumentException()
                    .isThrownBy(() -> new RedisProperties(null, 0, null, null, timeout, null))
                    .withMessage("Redis 명령 제한 시간은 양수여야 합니다.");
        }
    }
}
