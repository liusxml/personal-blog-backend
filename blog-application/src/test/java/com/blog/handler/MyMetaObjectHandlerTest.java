package com.blog.handler;

import com.blog.common.security.JwtAuthenticationDetails;
import lombok.Getter;
import lombok.Setter;
import org.apache.ibatis.reflection.MetaObject;
import org.apache.ibatis.reflection.SystemMetaObject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * MyMetaObjectHandler 离线单元测试
 *
 * @author liusxml
 * @since 1.8.0
 */
@DisplayName("MyMetaObjectHandler 审计字段填充测试")
class MyMetaObjectHandlerTest {

    private final MyMetaObjectHandler handler = new MyMetaObjectHandler();

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    @Test
    @DisplayName("updateFill 应强制覆盖先查再改实体上已存在的非空 updateTime 与 updateBy")
    void updateFillShouldOverwriteNonNullUpdateFields() {
        // 模拟登录用户 ID = 99
        UsernamePasswordAuthenticationToken auth =
                new UsernamePasswordAuthenticationToken("admin", null, List.of());
        auth.setDetails(new JwtAuthenticationDetails(new MockHttpServletRequest(), 99L));
        SecurityContextHolder.getContext().setAuthentication(auth);

        // 构造先查再改场景下已带有旧审计值的实体
        LocalDateTime staleTime = LocalDateTime.of(2025, 1, 1, 0, 0, 0);
        AuditableSample sample = new AuditableSample();
        sample.setUpdateTime(staleTime);
        sample.setUpdateBy(1L);

        MetaObject metaObject = SystemMetaObject.forObject(sample);
        handler.updateFill(metaObject);

        assertThat(sample.getUpdateTime()).isAfter(staleTime);
        assertThat(sample.getUpdateBy()).isEqualTo(99L);
    }

    @Getter
    @Setter
    static class AuditableSample {
        private LocalDateTime updateTime;
        private Long updateBy;
    }
}
