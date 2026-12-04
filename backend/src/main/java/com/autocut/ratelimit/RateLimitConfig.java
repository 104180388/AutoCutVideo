package com.autocut.ratelimit;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Clock;

/**
 * F06 — cấu hình cho bộ giới hạn tần suất.
 *
 * <p>{@link Clock} được đưa vào container thay vì gọi {@code Clock.systemUTC()}
 * rải rác trong code, để test có thể thay bằng đồng hồ nhích tay và không phải
 * {@code Thread.sleep}.
 */
@Configuration
public class RateLimitConfig {

    @Bean
    public Clock rateLimitClock() {
        return Clock.systemUTC();
    }

    @Bean
    public RateLimitGroupResolver rateLimitGroupResolver() {
        return new RateLimitGroupResolver();
    }
}
