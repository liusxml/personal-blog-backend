package com.blog.ai.controller;

import com.blog.ai.service.IOpsCiEventService;
import com.blog.common.exception.BusinessException;
import com.blog.common.exception.SystemErrorCode;
import com.blog.common.model.Result;
import org.apache.commons.codec.digest.HmacAlgorithms;
import org.apache.commons.codec.digest.HmacUtils;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;

import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * OpsWebhookController 离线单元测试
 *
 * @author liusxml
 * @since 1.8.0
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("OpsWebhookController 验签与 fail-closed 测试")
class OpsWebhookControllerTest {

    @Mock
    private IOpsCiEventService opsCiEventService;

    @Mock
    private Environment environment;

    private OpsWebhookController createController(String secret, String... activeProfiles) throws Exception {
        if (activeProfiles.length > 0) {
            when(environment.getActiveProfiles()).thenReturn(activeProfiles);
        }
        OpsWebhookController controller = new OpsWebhookController(opsCiEventService, environment);
        Field secretField = OpsWebhookController.class.getDeclaredField("webhookSecret");
        secretField.setAccessible(true);
        secretField.set(controller, secret);
        return controller;
    }

    @Test
    @DisplayName("@Value 注解应绑定正确的配置键 ops.webhook-secret")
    void webhookSecretValueKeyShouldMatchApplicationYaml() throws NoSuchFieldException {
        Value annotation = OpsWebhookController.class
                .getDeclaredField("webhookSecret")
                .getAnnotation(Value.class);

        assertThat(annotation).isNotNull();
        assertThat(annotation.value()).isEqualTo("${ops.webhook-secret:}");
    }

    @Test
    @DisplayName("合法 HMAC-SHA256 签名应通过验签并委派解析")
    void validSignatureShouldInvokeService() throws Exception {
        String secret = "super-secret-webhook-key";
        OpsWebhookController controller = createController(secret);

        byte[] payload = "{\"action\":\"completed\"}".getBytes(StandardCharsets.UTF_8);
        String signature = "sha256=" + new HmacUtils(HmacAlgorithms.HMAC_SHA_256, secret).hmacHex(payload);

        Result<String> result = controller.handleWebhook(signature, "workflow_run", payload);

        assertThat(result.data()).isEqualTo("OK");
        verify(opsCiEventService).parseAndRecord(payload);
    }

    @Test
    @DisplayName("非法签名应抛出 ACCESS_DENIED 异常且不调用 Service")
    void invalidSignatureShouldThrowAccessDenied() throws Exception {
        OpsWebhookController controller = createController("super-secret-webhook-key");
        byte[] payload = "{\"action\":\"completed\"}".getBytes(StandardCharsets.UTF_8);

        assertThatThrownBy(() -> controller.handleWebhook("sha256=deadbeef", "workflow_run", payload))
                .isInstanceOf(BusinessException.class)
                .extracting("errorCode")
                .isEqualTo(SystemErrorCode.ACCESS_DENIED);

        verifyNoInteractions(opsCiEventService);
    }

    @Test
    @DisplayName("生产环境未配置 webhook-secret 时必须 fail-closed 拒绝请求")
    void blankSecretInProdShouldFailClosed() throws Exception {
        OpsWebhookController controller = createController("", "prod");
        byte[] payload = "{\"action\":\"completed\"}".getBytes(StandardCharsets.UTF_8);

        assertThatThrownBy(() -> controller.handleWebhook("", "workflow_run", payload))
                .isInstanceOf(BusinessException.class)
                .extracting("errorCode")
                .isEqualTo(SystemErrorCode.ACCESS_DENIED);

        verifyNoInteractions(opsCiEventService);
    }

    @Test
    @DisplayName("开发环境未配置 webhook-secret 时允许跳过验签并忽略非 workflow_run 事件")
    void blankSecretInDevShouldAllowAndIgnoreOtherEvents() throws Exception {
        OpsWebhookController controller = createController("", "dev");
        byte[] payload = "{}".getBytes(StandardCharsets.UTF_8);

        Result<String> result = controller.handleWebhook("", "push", payload);

        assertThat(result.data()).isEqualTo("Ignored");
        verifyNoInteractions(opsCiEventService);
    }
}
