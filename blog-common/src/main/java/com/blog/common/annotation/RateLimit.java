package com.blog.common.annotation;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * 基于 Redis 原子计数的接口 IP 限流注解
 *
 * <p>标注在 Controller 接口方法上，由 {@code RateLimitInterceptor} 统一拦截执行。
 * 适用于公开高成本或防爆破接口（如 AI 问答、登录注册、匿名评论）。</p>
 *
 * @author liusxml
 * @since 1.8.0
 */
@Documented
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.RUNTIME)
public @interface RateLimit {

    /**
     * 限流业务键前缀（与客户端 IP 拼接为 Redis Key）
     */
    String keyPrefix();

    /**
     * 时间窗口内允许的最大请求次数
     */
    int maxRequests();

    /**
     * 时间窗口长度（秒）
     */
    int windowSeconds();
}
