package com.blog.security;

import com.blog.common.config.SecurityProperties;
import com.blog.common.security.JwtTokenProvider;
import com.blog.config.CorsConfig;
import com.blog.config.SecurityConfig;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.junit.jupiter.SpringExtension;
import org.springframework.test.context.web.WebAppConfiguration;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.context.WebApplicationContext;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;

import java.util.List;

import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Spring Security 6 分层过滤链离线权限矩阵测试（零外部 MySQL / Redis / Qdrant 依赖）
 *
 * @author liusxml
 * @since 1.8.0
 */
@ExtendWith(SpringExtension.class)
@WebAppConfiguration
@ContextConfiguration(classes = {
        SecurityChainTest.TestWebConfig.class,
        CorsConfig.class,
        SecurityConfig.class,
        JwtAuthenticationFilter.class
})
@TestPropertySource(properties = {
        "app.cors.allowed-origin-patterns=https://blog.chonkybird.com,https://admin.chonkybird.com"
})
@DisplayName("SecurityConfig 离线权限矩阵测试")
class SecurityChainTest {

    @Autowired
    private WebApplicationContext context;

    @Autowired
    private JwtTokenProvider jwtTokenProvider;

    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        Mockito.reset(jwtTokenProvider);
        mockMvc = MockMvcBuilders.webAppContextSetup(context)
                .apply(springSecurity())
                .build();
    }

    // ==================== 公开接口按 HTTP 方法精确放行 ====================

    @Test
    @DisplayName("匿名访问只读文章列表与匿名发表评论应放行")
    void anonymousPublicReadAndCommentCreateShouldPermit() throws Exception {
        mockMvc.perform(get("/api/v1/articles")).andExpect(status().isOk());
        mockMvc.perform(post("/api/v1/comments")).andExpect(status().isOk());
        mockMvc.perform(post("/api/v1/ai/ask")).andExpect(status().isOk());
    }

    @Test
    @DisplayName("匿名修改或删除评论必须被拦截返回 401")
    void anonymousCommentMutationShouldReturn401() throws Exception {
        mockMvc.perform(put("/api/v1/comments")).andExpect(status().isUnauthorized());
        mockMvc.perform(delete("/api/v1/comments/1")).andExpect(status().isUnauthorized());
    }

    // ==================== 管理端与 MCP 端点 RBAC 矩阵 ====================

    @Test
    @DisplayName("匿名访问管理端与缓存管理接口应返回 401")
    void anonymousAdminEndpointsShouldReturn401() throws Exception {
        mockMvc.perform(get("/api/v1/admin/articles")).andExpect(status().isUnauthorized());
        mockMvc.perform(get("/api/v1/admin/cache/stats")).andExpect(status().isUnauthorized());
        mockMvc.perform(post("/mcp")).andExpect(status().isUnauthorized());
    }

    @Test
    @WithMockUser(username = "normal", roles = "USER")
    @DisplayName("普通用户访问管理端、缓存管理及 MCP 端点应返回 403")
    void normalUserAdminEndpointsShouldReturn403() throws Exception {
        mockMvc.perform(get("/api/v1/admin/articles")).andExpect(status().isForbidden());
        mockMvc.perform(get("/api/v1/admin/cache/stats")).andExpect(status().isForbidden());
        mockMvc.perform(post("/mcp")).andExpect(status().isForbidden());
    }

    @Test
    @WithMockUser(username = "admin", roles = "ADMIN")
    @DisplayName("管理员访问管理端、缓存管理及 MCP 端点应放行")
    void adminEndpointsShouldPermitAdmin() throws Exception {
        mockMvc.perform(get("/api/v1/admin/articles")).andExpect(status().isOk());
        mockMvc.perform(get("/api/v1/admin/cache/stats")).andExpect(status().isOk());
        mockMvc.perform(post("/mcp")).andExpect(status().isOk());
    }

    // ==================== Actuator 过滤链隔离矩阵 ====================

    @Test
    @DisplayName("Actuator health 与 prometheus 应对内网探针放行，metrics/env 匿名返回 401")
    void actuatorAnonymousAccessMatrix() throws Exception {
        mockMvc.perform(get("/actuator/health")).andExpect(status().isOk());
        mockMvc.perform(get("/actuator/prometheus")).andExpect(status().isOk());
        mockMvc.perform(get("/actuator/metrics")).andExpect(status().isUnauthorized());
        mockMvc.perform(get("/actuator/env")).andExpect(status().isUnauthorized());
    }

    @Test
    @WithMockUser(username = "normal", roles = "USER")
    @DisplayName("普通用户访问 Actuator metrics 应返回 403")
    void actuatorMetricsForUserShouldReturn403() throws Exception {
        mockMvc.perform(get("/actuator/metrics")).andExpect(status().isForbidden());
    }

    @Test
    @DisplayName("携带管理员 JWT Bearer Token 访问 Actuator metrics 应放行（匹配管理后台仪表盘链路）")
    void actuatorMetricsWithAdminJwtShouldReturn200() throws Exception {
        when(jwtTokenProvider.validateToken("valid-admin-jwt")).thenReturn(true);
        when(jwtTokenProvider.getUsernameFromToken("valid-admin-jwt")).thenReturn("admin");
        when(jwtTokenProvider.getUserIdFromToken("valid-admin-jwt")).thenReturn(1L);
        when(jwtTokenProvider.getRolesFromToken("valid-admin-jwt")).thenReturn(List.of("ROLE_ADMIN"));
        when(jwtTokenProvider.getTokenTypeFromToken("valid-admin-jwt")).thenReturn("ACCESS");

        mockMvc.perform(get("/actuator/metrics/blog.articles.total.count")
                        .header("Authorization", "Bearer valid-admin-jwt"))
                .andExpect(status().isOk());
    }

    @Configuration
    @EnableWebMvc
    static class TestWebConfig {

        @Bean
        SecurityProperties securityProperties() {
            SecurityProperties properties = new SecurityProperties();
            properties.setPermitAllUrls(List.of("/v3/api-docs/**", "/swagger-ui/**"));
            return properties;
        }

        @Bean
        JwtTokenProvider jwtTokenProvider() {
            return Mockito.mock(JwtTokenProvider.class);
        }

        @Bean
        StringRedisTemplate stringRedisTemplate() {
            return Mockito.mock(StringRedisTemplate.class);
        }

        @Bean
        StubEndpointsController stubEndpointsController() {
            return new StubEndpointsController();
        }
    }

    @RestController
    static class StubEndpointsController {

        @GetMapping("/api/v1/articles")
        String articles() {
            return "ok";
        }

        @PostMapping("/api/v1/comments")
        String createComment() {
            return "ok";
        }

        @PutMapping("/api/v1/comments")
        String updateComment() {
            return "ok";
        }

        @DeleteMapping("/api/v1/comments/1")
        String deleteComment() {
            return "ok";
        }

        @PostMapping("/api/v1/ai/ask")
        String askAi() {
            return "ok";
        }

        @GetMapping("/api/v1/admin/articles")
        String adminArticles() {
            return "ok";
        }

        @GetMapping("/api/v1/admin/cache/stats")
        String adminCache() {
            return "ok";
        }

        @PostMapping("/mcp")
        String mcp() {
            return "ok";
        }

        @GetMapping("/actuator/health")
        String actuatorHealth() {
            return "ok";
        }

        @GetMapping("/actuator/prometheus")
        String actuatorPrometheus() {
            return "ok";
        }

        @GetMapping("/actuator/metrics")
        String actuatorMetrics() {
            return "ok";
        }

        @GetMapping("/actuator/metrics/blog.articles.total.count")
        String actuatorMetricDetail() {
            return "ok";
        }

        @GetMapping("/actuator/env")
        String actuatorEnv() {
            return "ok";
        }
    }
}
