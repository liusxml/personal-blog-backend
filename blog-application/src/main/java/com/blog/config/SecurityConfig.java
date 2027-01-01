package com.blog.config;

import com.blog.common.config.SecurityProperties;
import com.blog.security.JwtAuthenticationFilter;
import com.google.common.collect.ImmutableList;
import jakarta.servlet.DispatcherType;
import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.lang3.StringUtils;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.HttpStatusEntryPoint;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;

import java.util.List;
import java.util.Objects;

/**
 * Spring Security 6 分层安全过滤链配置
 *
 * <p>
 * 三条过滤链按优先级严格隔离：
 * <ol>
 *   <li>{@code @Order(1) actuatorChain}：仅匹配 {@code /actuator/**}，放行健康检查与 Prometheus 抓取（公网由 Caddy 阻断），
 *       其余监控指标端点（如 {@code /actuator/metrics/**}）强制校验 {@code ROLE_ADMIN}（支持管理员 JWT 或 HTTP Basic）；</li>
 *   <li>{@code @Order(2) jwtChain}：匹配 {@code /api/**} 与 MCP 协议端点，按 HTTP 方法精确放行公开读/写接口，
 *       对 {@code /api/v1/admin/**} 与 {@code /mcp/**} 强制要求 {@code ROLE_ADMIN}；</li>
 *   <li>{@code @Order(3) defaultChain}：处理其余路径（如开发期 Swagger 文档白名单与兜底认证）。</li>
 * </ol>
 * </p>
 *
 * @author liusxml
 * @since 1.0.0
 */
@Configuration
@EnableWebSecurity
@EnableMethodSecurity
public class SecurityConfig {

    private final SecurityProperties securityProperties;
    private final JwtAuthenticationFilter jwtAuthenticationFilter;

    public SecurityConfig(SecurityProperties securityProperties,
                          JwtAuthenticationFilter jwtAuthenticationFilter) {
        this.securityProperties = securityProperties;
        this.jwtAuthenticationFilter = jwtAuthenticationFilter;
    }

    /**
     * 禁用 Spring Boot 对 {@link JwtAuthenticationFilter} 的外层 Servlet 自动注册，
     * 避免该过滤器在 SecurityFilterChain 之外重复执行。
     */
    @Bean
    public FilterRegistrationBean<JwtAuthenticationFilter> jwtFilterRegistration(
            JwtAuthenticationFilter filter) {
        FilterRegistrationBean<JwtAuthenticationFilter> registration = new FilterRegistrationBean<>(filter);
        registration.setEnabled(false);
        return registration;
    }

    // ===================================================================
    // 1. Actuator 监控过滤链 (@Order(1))
    // ===================================================================

    @Bean
    @Order(1)
    public SecurityFilterChain actuatorChain(HttpSecurity http) throws Exception {
        http.securityMatcher("/actuator/**")
                .cors(Customizer.withDefaults())
                .csrf(AbstractHttpConfigurer::disable)
                .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(auth -> auth
                        // 仅放行 Docker 健康检查与内网 Prometheus 指标抓取（公网由 Caddyfile 阻断）
                        .requestMatchers(HttpMethod.GET,
                                "/actuator/health",
                                "/actuator/health/**",
                                "/actuator/prometheus").permitAll()
                        // 其余 Actuator 端点（含 /actuator/metrics/**供管理后台仪表盘使用）强制管理员鉴权
                        .anyRequest().hasRole("ADMIN"))
                .httpBasic(Customizer.withDefaults())
                .addFilterBefore(jwtAuthenticationFilter, UsernamePasswordAuthenticationFilter.class);
        return http.build();
    }

    // ===================================================================
    // 2. JWT API 与 MCP 协议过滤链 (@Order(2))
    // ===================================================================

    @Bean
    @Order(2)
    public SecurityFilterChain jwtChain(HttpSecurity http) throws Exception {
        http.securityMatcher("/api/**", "/mcp", "/mcp/**", "/sse")
                .cors(Customizer.withDefaults())
                .csrf(AbstractHttpConfigurer::disable)
                .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(auth -> auth
                        // 允许 ASYNC 类型请求（防止 SseEmitter 与 MCP Streamable HTTP 异步流结束时报 Access Denied）
                        .dispatcherTypeMatchers(DispatcherType.ASYNC).permitAll()
                        // 放行 CORS 预检请求
                        .requestMatchers(HttpMethod.OPTIONS, "/**").permitAll()
                        // 严格按 HTTP GET 放行公开只读业务接口
                        .requestMatchers(HttpMethod.GET,
                                "/api/v1/articles",
                                "/api/v1/articles/**",
                                "/api/v1/categories",
                                "/api/v1/categories/**",
                                "/api/v1/tags",
                                "/api/v1/tags/**",
                                "/api/v1/comments/tree",
                                "/api/v1/files/*/access-url",
                                "/api/v1/ai/health").permitAll()
                        // 严格按 HTTP POST 放行公开写接口（均受限流或 HMAC 验签保护；PUT/DELETE 评论强制认证）
                        .requestMatchers(HttpMethod.POST,
                                "/api/v1/auth/login",
                                "/api/v1/auth/register",
                                "/api/v1/ai/ask",
                                "/api/v1/webhooks/**",
                                "/api/v1/comments").permitAll()
                        // 所有管理端接口与 MCP 协议端点强制校验 ROLE_ADMIN（纵深防御）
                        .requestMatchers("/api/v1/admin/**", "/mcp", "/mcp/**", "/sse").hasRole("ADMIN")
                        // 其余所有业务 API 均要求已认证
                        .anyRequest().authenticated())
                // 未认证请求返回标准 401（而非 Spring Security 默认的 403），确保前端拦截器正确触发登录跳转
                .exceptionHandling(ex -> ex.authenticationEntryPoint(new HttpStatusEntryPoint(HttpStatus.UNAUTHORIZED)))
                .addFilterBefore(jwtAuthenticationFilter, UsernamePasswordAuthenticationFilter.class);
        return http.build();
    }

    // ===================================================================
    // 3. 默认兜底过滤链 (@Order(3)) - 文档白名单与剩余路径认证
    // ===================================================================

    @Bean
    @Order(3)
    public SecurityFilterChain defaultChain(HttpSecurity http) throws Exception {
        List<String> publicDocUrls = getSafePermitAllUrls();
        http.csrf(AbstractHttpConfigurer::disable)
                .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.IF_REQUIRED))
                .authorizeHttpRequests(auth -> {
                    auth.dispatcherTypeMatchers(DispatcherType.ASYNC).permitAll();
                    if (CollectionUtils.isNotEmpty(publicDocUrls)) {
                        auth.requestMatchers(HttpMethod.GET, publicDocUrls.toArray(new String[0])).permitAll();
                    }
                    auth.anyRequest().authenticated();
                })
                .formLogin(form -> form.defaultSuccessUrl("/swagger-ui.html", true))
                .httpBasic(Customizer.withDefaults());
        return http.build();
    }

    @Bean
    public PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder();
    }

    private List<String> getSafePermitAllUrls() {
        List<String> rawUrls = securityProperties.getPermitAllUrls();
        if (CollectionUtils.isEmpty(rawUrls)) {
            return ImmutableList.of();
        }
        return rawUrls.stream()
                .filter(Objects::nonNull)
                .filter(StringUtils::isNotBlank)
                .map(StringUtils::trim)
                .map(this::ensureLeadingSlash)
                .collect(ImmutableList.toImmutableList());
    }

    private String ensureLeadingSlash(String path) {
        return path.startsWith("/") ? path : "/" + path;
    }
}
