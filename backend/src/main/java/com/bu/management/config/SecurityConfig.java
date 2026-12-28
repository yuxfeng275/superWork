package com.bu.management.config;

import com.bu.management.constant.PositionRoles;
import com.bu.management.security.JwtAuthenticationFilter;
import com.bu.management.vo.Result;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

/**
 * Spring Security 配置
 *
 * @author BU Team
 * @since 2026-04-02
 */
@Configuration
@EnableWebSecurity
@EnableMethodSecurity
@RequiredArgsConstructor
public class SecurityConfig {

    private final JwtAuthenticationFilter jwtAuthenticationFilter;
    private final com.bu.management.security.PasswordChangeGateFilter passwordChangeGateFilter;
    private final ObjectMapper objectMapper;

    /**
     * 密码编码器
     */
    @Bean
    public PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder();
    }

    /**
     * Security 过滤器链
     */
    @Bean
    public SecurityFilterChain securityFilterChain(HttpSecurity http) throws Exception {
        http
                // 禁用 CSRF（使用 JWT 不需要）
                .csrf(AbstractHttpConfigurer::disable)

                // 配置授权规则
                .authorizeHttpRequests(auth -> auth
                        // SSE 等异步响应在完成时会以 ASYNC 分派重入过滤器链（JwtAuthenticationFilter 作为
                        // OncePerRequestFilter 默认跳过 ASYNC 分派），此处放行内部重分派，避免已认证请求被 401 覆盖
                        .dispatcherTypeMatchers(DispatcherType.ASYNC, DispatcherType.ERROR).permitAll()
                        // 登录公开，账号创建仅允许管理岗位执行
                        .requestMatchers("/api/auth/login").permitAll()
                        .requestMatchers("/api/auth/register").hasAnyRole(
                                PositionRoles.DIRECTOR,
                                PositionRoles.DEPUTY_DIRECTOR,
                                PositionRoles.BUSINESS_OWNER,
                                PositionRoles.EFFECTIVENESS_OWNER,
                                "BU_ADMIN"
                        )
                        // 允许访问 Swagger 文档
                        .requestMatchers(
                                "/doc.html",
                                "/swagger-ui.html",
                                "/swagger-ui/**",
                                "/v3/api-docs/**",
                                "/swagger-resources/**",
                                "/webjars/**"
                        ).permitAll()
                        // 允许访问健康检查
                        .requestMatchers("/internal/ai-agent/**").permitAll()
                        // agent-autoloop 读取项目事实 / 回写晨报：同样靠 X-Sidecar-Token 校验
                        .requestMatchers("/internal/project-context/**").permitAll()
                        // 商机跟进问句的企微回复入站：同样靠 X-Sidecar-Token 校验
                        .requestMatchers("/internal/opportunity/**").permitAll()
                        // 供 ai-sidecar 取企微智能机器人凭据，靠 X-Sidecar-Token 校验
                        .requestMatchers("/internal/wecom/**").permitAll()
                        .requestMatchers("/api/wecom/callback").permitAll()
                        .requestMatchers("/api/ai-agent/health").permitAll()
                        .requestMatchers("/actuator/health", "/actuator/health/**").permitAll()
                        // 其他所有请求需要认证
                        .anyRequest().authenticated()
                )

                // 区分登录失效和权限不足，便于前端正确跳转登录页
                .exceptionHandling(exception -> exception
                        .authenticationEntryPoint((request, response, authException) ->
                                writeErrorResponse(response, HttpStatus.UNAUTHORIZED, "登录已失效，请重新登录"))
                        .accessDeniedHandler((request, response, accessDeniedException) ->
                                writeErrorResponse(response, HttpStatus.FORBIDDEN, "无访问权限"))
                )

                // 配置会话管理（无状态）
                .sessionManagement(session -> session
                        .sessionCreationPolicy(SessionCreationPolicy.STATELESS)
                )

                // 添加 JWT 过滤器
                .addFilterBefore(jwtAuthenticationFilter, UsernamePasswordAuthenticationFilter.class)
                .addFilterAfter(passwordChangeGateFilter,
                        com.bu.management.security.JwtAuthenticationFilter.class);

        return http.build();
    }

    private void writeErrorResponse(HttpServletResponse response,
                                    HttpStatus status,
                                    String message) throws IOException {
        response.setStatus(status.value());
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        objectMapper.writeValue(response.getWriter(), Result.error(status.value(), message));
    }
}
