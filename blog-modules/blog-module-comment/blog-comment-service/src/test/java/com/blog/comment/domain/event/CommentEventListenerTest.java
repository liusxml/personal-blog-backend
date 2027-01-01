package com.blog.comment.domain.event;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.annotation.RestrictedTransactionalEventListenerFactory;
import org.springframework.transaction.event.TransactionalEventListener;

import java.lang.reflect.Method;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

/**
 * CommentEventListener Spring 6.2 事务监听器启动期契约校验测试
 *
 * @author liusxml
 * @since 1.8.0
 */
@DisplayName("CommentEventListener 事务监听器契约测试")
class CommentEventListenerTest {

    @Test
    @DisplayName("所有 @TransactionalEventListener 方法必须通过 Spring 6.2 RestrictedTransactionalEventListenerFactory 启动期校验")
    void allTransactionalEventListenersShouldPassSpring62Validation() {
        RestrictedTransactionalEventListenerFactory factory = new RestrictedTransactionalEventListenerFactory();
        int checkedCount = 0;

        for (Method method : CommentEventListener.class.getDeclaredMethods()) {
            if (method.isAnnotationPresent(TransactionalEventListener.class)) {
                checkedCount++;
                assertThatCode(() -> factory.createApplicationListener(
                        "commentEventListener", CommentEventListener.class, method))
                        .as("方法 %s 必须满足 Spring 6.2 事务传播契约", method.getName())
                        .doesNotThrowAnyException();
            }
        }

        assertThat(checkedCount).isEqualTo(5);
    }
}
