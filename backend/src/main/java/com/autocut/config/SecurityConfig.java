package com.autocut.config;

import com.autocut.auth.JwtAuthFilter;
import com.autocut.auth.TicketAuthFilter;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;

import java.nio.charset.StandardCharsets;
import java.util.Map;

/**
 * Cấu hình bảo mật trung tâm: JWT stateless, BCrypt(12), vé ?ticket= và CORS fail-closed (F01 + F05).
 */
@Configuration
@EnableWebSecurity
public class SecurityConfig {

    private static final ObjectMapper JSON = new ObjectMapper();

    @Bean
    public PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder(12);
    }

    @Bean
    public CorsConfigurationSource corsConfigurationSource(
            com.autocut.service.ConfigService configService,
            Environment environment) {
        boolean devLike = WebConfig.isDevLike(environment.getActiveProfiles());
        CorsConfiguration config = CorsSettings.build(
                configService.getEnv(CorsSettings.ENV_KEY, null), devLike);

        UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
        source.registerCorsConfiguration("/**", config);
        return source;
    }

    @Bean
    public SecurityFilterChain securityFilterChain(
            HttpSecurity http,
            JwtAuthFilter jwtAuthFilter,
            TicketAuthFilter ticketAuthFilter,
            com.autocut.ratelimit.RateLimitFilter rateLimitFilter,
            CorsConfigurationSource corsConfigurationSource) throws Exception {

        http
                .cors(cors -> cors.configurationSource(corsConfigurationSource))
                .csrf(csrf -> csrf.disable())
                .sessionManagement(sm -> sm.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .exceptionHandling(eh -> eh
                        .authenticationEntryPoint((req, res, ex) ->
                                writeSecurityError(res, HttpServletResponse.SC_UNAUTHORIZED, "AUTH_REQUIRED",
                                        "Yêu cầu đăng nhập để truy cập tài nguyên này."))
                        .accessDeniedHandler((req, res, ex) ->
                                writeSecurityError(res, HttpServletResponse.SC_FORBIDDEN, "ACCESS_DENIED",
                                        "Bạn không có quyền truy cập tài nguyên này."))
                )
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers(HttpMethod.OPTIONS, "/**").permitAll()
                        .requestMatchers("/", "/actuator/health", "/error").permitAll()
                        .requestMatchers(HttpMethod.POST,
                                "/api/v1/auth/login",
                                "/api/v1/auth/refresh",
                                "/api/v1/auth/logout").permitAll()
                        // Các endpoint yêu cầu biết "ai đang gọi" thì vẫn phải đăng nhập:
                        // /api/v1/auth/me, change-password và /tickets cần danh tính thật.
                        .requestMatchers("/api/v1/auth/**").authenticated()
                        // F02/AD-5: API upload cần biết người gọi là ai để ghi tệp vào
                        // đúng thư mục và để không ai đọc được phiên upload của người khác.
                        // Trước đây rơi vào anyRequest().permitAll() nên request ẩn danh
                        // vẫn tạo được phiên và rơi vào thư mục 'guest' dùng chung.
                        .requestMatchers("/api/v1/uploads/**").authenticated()
                        // F06: phần còn lại mở cho cả người chưa đăng nhập. Hàng rào giới hạn
                        // nằm ở RateLimitFilter với bảng riêng cho guest (analyze 1/ngày,
                        // render 2/ngày) — chặt hơn hẳn user đã đăng nhập.
                        .anyRequest().permitAll()
                )
                .addFilterBefore(jwtAuthFilter, UsernamePasswordAuthenticationFilter.class)
                .addFilterAfter(ticketAuthFilter, JwtAuthFilter.class)
                // F06: đặt SAU hai filter xác thực, vì phải biết người gọi là ai mới
                // chọn được khoá theo userId. Đặt trước thì mọi request đều bị coi là
                // ẩn danh và khoá theo IP — cả lớp học chung NAT sẽ đè lên nhau.
                .addFilterAfter(rateLimitFilter, com.autocut.auth.TicketAuthFilter.class);

        return http.build();
    }

    private static void writeSecurityError(HttpServletResponse res, int status, String code, String message)
            throws java.io.IOException {
        res.setStatus(status);
        res.setCharacterEncoding(StandardCharsets.UTF_8.name());
        res.setContentType(MediaType.APPLICATION_JSON_VALUE);
        JSON.writeValue(res.getWriter(), Map.of(
                "error", Map.of(
                        "code", code,
                        "message", message,
                        "details", Map.of()
                )
        ));
    }
}
