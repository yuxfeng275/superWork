package com.bu.management.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;

import com.bu.management.annotation.RequirePermission;
import com.bu.management.service.DeliveryWorkbenchService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

/**
 * DeliveryWorkbenchController 安全注解契约与 HTTP 400/403/404/409 状态码映射单测。
 */
@ExtendWith(MockitoExtension.class)
class DeliveryWorkbenchControllerTest {

    @Mock private DeliveryWorkbenchService deliveryService;

    private DeliveryWorkbenchController controller;

    @BeforeEach
    void setUp() {
        controller = new DeliveryWorkbenchController(deliveryService);
    }

    @Test
    @DisplayName("声明类级 @RequirePermission(project:view)")
    void declaresClassLevelPermission() {
        RequirePermission perm = DeliveryWorkbenchController.class.getAnnotation(RequirePermission.class);
        assertThat(perm).isNotNull();
        assertThat(perm.value()).containsExactly("project:view");
    }

    @Test
    @DisplayName("400 / 401 / 403 / 404 / 409 领域与运行时异常正确映射为真实 HTTP 状态码")
    void mapsExceptionsToHttpStatuses() {
        when(deliveryService.create(eq(1L), any()))
                .thenThrow(new IllegalArgumentException("模板不合法"));
        when(deliveryService.clarify(eq(1L), eq(10L), any()))
                .thenThrow(new DeliveryWorkbenchService.DeliveryUnauthorizedException("账号已禁用"));
        when(deliveryService.getDetail(1L, 10L))
                .thenThrow(new DeliveryWorkbenchService.DeliveryForbiddenException("无权访问"));
        when(deliveryService.reconcile(1L, 10L))
                .thenThrow(new SecurityException("越权"));
        when(deliveryService.getDetail(1L, 999L))
                .thenThrow(new DeliveryWorkbenchService.DeliveryNotFoundException("不存在"));
        when(deliveryService.patch(eq(1L), eq(10L), any()))
                .thenThrow(new DeliveryWorkbenchService.DeliveryConflictException("版本冲突"));
        when(deliveryService.gate(eq(1L), eq(10L), any()))
                .thenThrow(new IllegalStateException("磁盘熔断"));

        ResponseEntity<?> r400 = controller.create(null, 1L);
        ResponseEntity<?> r401 = controller.clarify(10L, null, 1L);
        ResponseEntity<?> r403 = controller.getDetail(10L, 1L);
        ResponseEntity<?> r403Sec = controller.reconcile(10L, 1L);
        ResponseEntity<?> r404 = controller.getDetail(999L, 1L);
        ResponseEntity<?> r409 = controller.patch(10L, null, 1L);
        ResponseEntity<?> r409State = controller.gate(10L, null, 1L);

        assertThat(r400.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(r401.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(r403.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(r403Sec.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(r404.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(r409.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(r409State.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
    }
}
