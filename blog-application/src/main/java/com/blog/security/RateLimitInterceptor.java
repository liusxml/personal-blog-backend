package com.blog.security;

import com.blog.common.annotation.RateLimit;
import com.blog.common.exception.SystemErrorCode;
import com.blog.common.model.Result;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.lang.NonNull;
import org.springframework.stereotype.Component;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerInterceptor;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * Redis Lua 原子固定窗口限流拦截器
 *
 * <p>
 * 设计要点：
 * <ul>
 *   <li>通过单条 Lua 脚本原子执行 {@code INCR + EXPIRE}，消除竞态与永不过期脏 Key；</li>
 *   <li>客户端 IP 取自 {@link HttpServletRequest#getRemoteAddr()}（生产由 Caddy + {@code server.forward-headers-strategy: framework} 还原真实访客 IP）；</li>
 *   <li>Redis 异常时采用 fail-open 放行并记 WARN 日志，避免中间件抖动导致公开站完全不可用。</li>
 * </ul>
 * </p>
 *
 * @author liusxml
 * @since 1.8.0
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class RateLimitInterceptor implements HandlerInterceptor {

    private static final String KEY_NAMESPACE = "rate_limit:";

    private static final DefaultRedisScript<Long> RATE_LIMIT_SCRIPT;

    static {
        RATE_LIMIT_SCRIPT = new DefaultRedisScript<>();
        RATE_LIMIT_SCRIPT.setResultType(Long.class);
        RATE_LIMIT_SCRIPT.setScriptText("""
                local current = redis.call('INCR', KEYS[1])
                if current == 1 then
                  redis.call('EXPIRE', KEYS[1], ARGV[1])
                end
                return current""");
    }

    private final StringRedisTemplate stringRedisTemplate;
    private final ObjectMapper objectMapper;

    @Override
    public boolean preHandle(
            @NonNull HttpServletRequest request,
            @NonNull HttpServletResponse response,
            @NonNull Object handler) throws IOException {
        if (!(handler instanceof HandlerMethod handlerMethod)) {
            return true;
        }

        RateLimit rateLimit = handlerMethod.getMethodAnnotation(RateLimit.class);
        if (rateLimit == null) {
            return true;
        }

        String clientIp = resolveClientIp(request);
        String redisKey = KEY_NAMESPACE + rateLimit.keyPrefix() + ":" + clientIp;

        boolean exceeded;
        try {
            Long count = stringRedisTemplate.execute(
                    RATE_LIMIT_SCRIPT,
                    List.of(redisKey),
                    String.valueOf(rateLimit.windowSeconds()));
            exceeded = count != null && count > rateLimit.maxRequests();
            if (exceeded) {
                log.warn("触发接口限流: prefix={}, ip={}, count={}/{}, window={}s",
                        rateLimit.keyPrefix(), clientIp, count, rateLimit.maxRequests(), rateLimit.windowSeconds());
            }
        } catch (Exception e) {
            // Redis 短暂不可用时 fail-open，防止雪崩阻断正常业务
            log.warn("限流组件读取 Redis 异常，降级放行: key={}, error={}", redisKey, e.getMessage());
            return true;
        }

        if (exceeded) {
            writeTooManyRequests(response, rateLimit.windowSeconds());
            return false;
        }

        return true;
    }

    private String resolveClientIp(HttpServletRequest request) {
        String remoteAddr = request.getRemoteAddr();
        return StringUtils.isNotBlank(remoteAddr) ? remoteAddr.trim() : "unknown";
    }

    private void writeTooManyRequests(HttpServletResponse response, int retryAfterSeconds) throws IOException {
        response.setStatus(HttpStatus.TOO_MANY_REQUESTS.value());
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setHeader("Retry-After", String.valueOf(retryAfterSeconds));
        Result<Void> body = Result.error(SystemErrorCode.TOO_MANY_REQUESTS);
        response.getWriter().write(objectMapper.writeValueAsString(body));
    }
}
