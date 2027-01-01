package com.blog.security;

import com.blog.common.annotation.RateLimit;
import com.blog.common.exception.SystemErrorCode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentMatchers;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.method.HandlerMethod;

import java.lang.reflect.Method;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * RateLimitInterceptor 离线单元测试
 *
 * @author liusxml
 * @since 1.8.0
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("RateLimitInterceptor 单元测试")
class RateLimitInterceptorTest {

    @Mock
    private StringRedisTemplate stringRedisTemplate;

    private RateLimitInterceptor interceptor;
    private HandlerMethod limitedHandler;
    private HandlerMethod unlimitedHandler;

    @BeforeEach
    void setUp() throws NoSuchMethodException {
        interceptor = new RateLimitInterceptor(stringRedisTemplate, new ObjectMapper());
        DummyController target = new DummyController();
        Method limitedMethod = DummyController.class.getDeclaredMethod("limitedEndpoint");
        Method unlimitedMethod = DummyController.class.getDeclaredMethod("unlimitedEndpoint");
        limitedHandler = new HandlerMethod(target, limitedMethod);
        unlimitedHandler = new HandlerMethod(target, unlimitedMethod);
    }

    @Test
    @DisplayName("未标注 @RateLimit 的方法直接放行且不访问 Redis")
    void shouldPassWithoutRedisWhenNoAnnotation() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest();
        MockHttpServletResponse response = new MockHttpServletResponse();

        boolean allowed = interceptor.preHandle(request, response, unlimitedHandler);

        assertThat(allowed).isTrue();
        verifyNoInteractions(stringRedisTemplate);
    }

    @Test
    @DisplayName("窗口内未超限请求应放行")
    void shouldAllowWhenWithinLimit() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setRemoteAddr("203.0.113.10");
        MockHttpServletResponse response = new MockHttpServletResponse();

        when(stringRedisTemplate.execute(ArgumentMatchers.<RedisScript<Long>>any(), eq(List.of("rate_limit:ai:ask:203.0.113.10")), eq("60")))
                .thenReturn(2L);

        boolean allowed = interceptor.preHandle(request, response, limitedHandler);

        assertThat(allowed).isTrue();
        assertThat(response.getStatus()).isEqualTo(HttpStatus.OK.value());
    }

    @Test
    @DisplayName("超过阈值应拒绝并返回 HTTP 429 与 Retry-After 头")
    void shouldRejectWith429WhenExceedingLimit() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setRemoteAddr("203.0.113.10");
        MockHttpServletResponse response = new MockHttpServletResponse();

        when(stringRedisTemplate.execute(ArgumentMatchers.<RedisScript<Long>>any(), eq(List.of("rate_limit:ai:ask:203.0.113.10")), eq("60")))
                .thenReturn(3L);

        boolean allowed = interceptor.preHandle(request, response, limitedHandler);

        assertThat(allowed).isFalse();
        assertThat(response.getStatus()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS.value());
        assertThat(response.getHeader("Retry-After")).isEqualTo("60");
        assertThat(response.getContentAsString()).contains(String.valueOf(SystemErrorCode.TOO_MANY_REQUESTS.getCode()));
    }

    @Test
    @DisplayName("Redis 异常时应 fail-open 放行，避免中间件抖动导致主站不可用")
    void shouldFailOpenWhenRedisThrowsException() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setRemoteAddr("203.0.113.10");
        MockHttpServletResponse response = new MockHttpServletResponse();

        when(stringRedisTemplate.execute(ArgumentMatchers.<RedisScript<Long>>any(), anyList(), eq("60")))
                .thenThrow(new RuntimeException("Redis connection refused"));

        boolean allowed = interceptor.preHandle(request, response, limitedHandler);

        assertThat(allowed).isTrue();
    }

    static class DummyController {
        @RateLimit(keyPrefix = "ai:ask", maxRequests = 2, windowSeconds = 60)
        void limitedEndpoint() {
        }

        void unlimitedEndpoint() {
        }
    }
}
