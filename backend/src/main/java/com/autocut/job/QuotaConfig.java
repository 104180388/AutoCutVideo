package com.autocut.job;

import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Cắm {@link QuotaService} mặc định vào context.
 *
 * <p>Dùng {@code @ConditionalOnMissingBean} để khi F16 hoặc F49 khai báo một bean
 * thật, bean đó thắng và bản no-op tự rút lui — không cần sửa file này.
 */
@Configuration
public class QuotaConfig {

    @Bean
    @ConditionalOnMissingBean(QuotaService.class)
    public QuotaService quotaService() {
        return QuotaService.NO_OP;
    }
}
