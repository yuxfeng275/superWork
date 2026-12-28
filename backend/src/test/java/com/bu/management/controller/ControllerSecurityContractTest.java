package com.bu.management.controller;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.bu.management.annotation.RequirePermission;
import com.bu.management.annotation.RequireUsername;
import com.bu.management.dto.BuKeyMatterRequest;
import com.bu.management.dto.RegisterRequest;
import com.bu.management.dto.UserRequest;
import com.bu.management.entity.BuKeyMatterParticipant;
import com.bu.management.exception.ForbiddenOperationException;
import com.bu.management.exception.GlobalExceptionHandler;
import com.bu.management.mapper.BuKeyMatterParticipantMapper;
import com.bu.management.vo.BuKeyMatterAccessView;
import com.bu.management.vo.BuKeyMatterParticipantView;
import com.bu.management.vo.BuKeyMatterView;
import com.bu.management.vo.Result;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.core.type.filter.AnnotationTypeFilter;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Parameter;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class ControllerSecurityContractTest {

    /**
     * 显式豁免的 Controller 清单（禁止随意新增；每项必须有明确鉴权机制说明）：
     * - 企微官方回调（签名校验）：WeComCallbackController
     * - 内部服务回调（/internal/**，统一走 SidecarTokenGuard fail-closed）：
     *   AiAgentInternalController / OpportunityReplyInternalController / ProjectContextInternalController
     *   WeComAibotInternalController / WeComChatController / WeComInboundController
     * - 已登录用户本人自助 / AI 工作台自校验（Spring Security JWT + @RequestAttribute("userId") 项目/本人校验）：
     *   AgentRunController / AiAgentController / AiAssistantModelController / AiBriefController
     *   AiCapabilityController / AiFileController / AiGateController / AiNoticeController
     *   ConfirmationController / KnowledgeController / UserTodoController
     */
    private static final Set<Class<?>> EXEMPT_CONTROLLERS = Set.of(
            WeComCallbackController.class,
            AiAgentInternalController.class,
            OpportunityReplyInternalController.class,
            ProjectContextInternalController.class,
            WeComAibotInternalController.class,
            WeComChatController.class,
            WeComInboundController.class,
            AgentRunController.class,
            AiAgentController.class,
            AiAssistantModelController.class,
            AiBriefController.class,
            AiCapabilityController.class,
            AiFileController.class,
            AiGateController.class,
            AiNoticeController.class,
            ConfirmationController.class,
            KnowledgeController.class,
            UserTodoController.class
    );

    /**
     * 显式豁免的单个方法清单（类内其余方法仍受 @RequirePermission 守卫）：
     * - AuthController#login：公开登录入口
     * - AuthController#changePassword / myMenus / myMenuTree：已登录用户自助接口
     * - AiRunController#list / detail：已登录用户按项目成员自校验
     * - AiRunController#triggerByToken / syncCheckByToken：/internal/** 走 fail-closed token 校验
     */
    private static final Set<String> EXEMPT_METHODS = Set.of(
            "AuthController#login",
            "AuthController#changePassword",
            "AuthController#myMenus",
            "AuthController#myMenuTree",
            "AiRunController#list",
            "AiRunController#detail",
            "AiRunController#triggerByToken",
            "AiRunController#syncCheckByToken"
    );

    @Test
    void everyControllerEndpointDeclaresPermissionOrExplicitExemption() throws Exception {
        ClassPathScanningCandidateComponentProvider scanner =
                new ClassPathScanningCandidateComponentProvider(false);
        scanner.addIncludeFilter(new AnnotationTypeFilter(RestController.class));
        Set<BeanDefinition> candidates = scanner.findCandidateComponents("com.bu.management.controller");

        assertThat(candidates).isNotEmpty();

        for (BeanDefinition candidate : candidates) {
            Class<?> controller = Class.forName(candidate.getBeanClassName());
            if (EXEMPT_CONTROLLERS.contains(controller)) {
                continue;
            }
            boolean hasClassAuth = controller.getAnnotation(RequirePermission.class) != null
                    || controller.getAnnotation(RequireUsername.class) != null;

            Arrays.stream(controller.getDeclaredMethods())
                    .filter(method -> AnnotatedElementUtils.hasAnnotation(method, RequestMapping.class))
                    .forEach(method -> {
                        String key = controller.getSimpleName() + "#" + method.getName();
                        if (EXEMPT_METHODS.contains(key)) {
                            return;
                        }
                        boolean hasMethodAuth = method.getAnnotation(RequirePermission.class) != null
                                || method.getAnnotation(RequireUsername.class) != null;
                        assertThat(hasMethodAuth || hasClassAuth)
                                .as("%s 缺少 @RequirePermission/@RequireUsername 声明且不在豁免清单中", key)
                                .isTrue();
                    });
        }
    }

    @Test
    void quotationAndOpportunitySensitiveEndpointsRequirePermissionsAndServerIdentity() {
        assertThat(findMethod(QuotationController.class, "decideDiscount")
                .getAnnotation(RequirePermission.class))
                .isNotNull()
                .extracting(RequirePermission::value)
                .isEqualTo(new String[]{"quotation:approve"});
        assertThat(findMethod(QuotationController.class, "reprice")
                .getAnnotation(RequirePermission.class))
                .isNotNull()
                .extracting(RequirePermission::value)
                .isEqualTo(new String[]{"quotation:approve"});

        assertUserIdRequestAttribute(findMethod(QuotationController.class, "updateStatus"));
        assertUserIdRequestAttribute(findMethod(QuotationController.class, "requestDiscount"));
        assertUserIdRequestAttribute(findMethod(QuotationController.class, "decideDiscount"));
        assertUserIdRequestAttribute(findMethod(OpportunityFollowUpController.class, "confirm"));
    }

    @Test
    void prodConfigDisablesSwaggerAndKnife4j() {
        String prodYml = readClasspathResource("application-prod.yml");

        assertThat(prodYml)
                .contains("knife4j:")
                .contains("enable: false")
                .contains("springdoc:")
                .contains("api-docs:")
                .contains("swagger-ui:")
                .contains("enabled: false");
    }

    @Test
    void userManagementRequiresSystemUserPermission() throws Exception {
        Method create = UserController.class.getMethod("create", UserRequest.class);

        assertThat(create.getAnnotation(RequirePermission.class))
                .isNotNull()
                .extracting(RequirePermission::value)
                .isEqualTo(new String[]{"system:user:create"});
    }

    @Test
    void userDirectoryIsAvailableToOrganizationViewers() {
        RequirePermission permission = UserController.class.getAnnotation(RequirePermission.class);

        assertThat(permission.value())
                .containsExactlyInAnyOrder("system:user:list", "org:view");
    }

    @Test
    void registrationRequiresSystemUserCreatePermission() throws Exception {
        Method register = AuthController.class.getMethod("register", RegisterRequest.class);

        assertThat(register.getAnnotation(RequirePermission.class))
                .isNotNull()
                .extracting(RequirePermission::value)
                .isEqualTo(new String[]{"system:user:create"});
    }

    @Test
    void workflowManagementRequiresSystemWorkflowPermission() {
        RequirePermission permission = WorkflowConfigController.class.getAnnotation(RequirePermission.class);

        assertThat(permission)
                .isNotNull()
                .extracting(RequirePermission::value)
                .isEqualTo(new String[]{"system:workflow:list"});
    }

    @Test
    void keyMattersHaveNoClassLevelUsernameWhitelistOrPermission() {
        assertThat(BuKeyMatterController.class.getAnnotation(RequireUsername.class)).isNull();
        assertThat(BuKeyMatterController.class.getAnnotation(RequirePermission.class)).isNull();
    }

    @Test
    void keyMatterAccessEndpointUsesViewFeedbackOrManagePermission() throws Exception {
        Method access = BuKeyMatterController.class.getMethod("access", Long.class, String.class);

        assertThat(access.getAnnotation(GetMapping.class)).isNotNull();
        assertThat(access.getAnnotation(RequirePermission.class))
                .isNotNull()
                .extracting(RequirePermission::value)
                .isEqualTo(new String[]{"bu:key-matter:view", "bu:key-matter:feedback", "bu:key-matter:manage"});
    }

    @Test
    void keyMatterMyDeadlineRemindersEndpointUsesViewFeedbackOrManagePermission() throws Exception {
        Method reminders = BuKeyMatterController.class.getMethod("myDeadlineReminders", Long.class, String.class);

        assertThat(reminders.getAnnotation(GetMapping.class)).isNotNull();
        assertThat(reminders.getAnnotation(RequirePermission.class))
                .isNotNull()
                .extracting(RequirePermission::value)
                .isEqualTo(new String[]{"bu:key-matter:view", "bu:key-matter:feedback", "bu:key-matter:manage"});
    }

    @Test
    void keyMatterReadEndpointsAllowViewOrManage() {
        for (String name : new String[]{"list", "meeting", "get"}) {
            Method method = findMethod(BuKeyMatterController.class, name);
            assertThat(method.getAnnotation(RequirePermission.class))
                    .as("GET %s 权限", name)
                    .isNotNull()
                    .extracting(RequirePermission::value)
                    .isEqualTo(new String[]{"bu:key-matter:view", "bu:key-matter:manage"});
        }
    }

    @Test
    void keyMatterWriteEndpointsUseCreateOwnOrManagePermission() {
        Method create = findMethod(BuKeyMatterController.class, "create");
        assertThat(create.getAnnotation(RequirePermission.class))
                .isNotNull()
                .extracting(RequirePermission::value)
                .isEqualTo(new String[]{"bu:key-matter:feedback", "bu:key-matter:manage"});
        Method update = findMethod(BuKeyMatterController.class, "update");
        assertThat(update.getAnnotation(RequirePermission.class))
                .as("update 权限")
                .isNotNull()
                .extracting(RequirePermission::value)
                .isEqualTo(new String[]{"bu:key-matter:feedback", "bu:key-matter:manage"});
        Method delete = findMethod(BuKeyMatterController.class, "delete");
        assertThat(delete.getAnnotation(RequirePermission.class))
                .as("delete 权限")
                .isNotNull()
                .extracting(RequirePermission::value)
                .isEqualTo(new String[]{"bu:key-matter:view", "bu:key-matter:feedback", "bu:key-matter:manage"});
    }

    @Test
    void keyMatterWeeklyEndpointsRequireFeedbackOrManagePermission() {
        for (String name : new String[]{"upsertWeeklyUpdate", "deleteWeeklyUpdate"}) {
            Method method = findMethod(BuKeyMatterController.class, name);
            assertThat(method.getAnnotation(RequirePermission.class))
                    .as("%s 权限", name)
                    .isNotNull()
                    .extracting(RequirePermission::value)
                    .isEqualTo(new String[]{"bu:key-matter:feedback", "bu:key-matter:manage"});
        }
    }

    @Test
    void writeActionsReceiveAuthenticatedUserId() {
        assertUserIdRequestAttribute(findMethod(RequirementController.class, "create"));
        assertUserIdRequestAttribute(findMethod(RequirementEvaluationController.class, "submitEvaluation"));
        assertUserIdRequestAttribute(findMethod(BuDecisionController.class, "makeDecision"));
    }

    @Test
    void emailActionsReceiveAuthenticatedUserId() {
        assertUserIdRequestAttribute(findMethod(EmailController.class, "save"));
        assertUserIdRequestAttribute(findMethod(EmailController.class, "sync"));
        assertUserIdRequestAttribute(findMethod(EmailController.class, "message"));
        assertUserIdRequestAttribute(findMethod(EmailController.class, "regenerate"));
        assertUserIdRequestAttribute(findMethod(EmailController.class, "generateInterpretation"));
        assertUserIdRequestAttribute(findMethod(EmailController.class, "startGrouping"));
    }

    @Test
    void systemConfigWritesReceiveAuthenticatedUserId() {
        assertUserIdRequestAttribute(findMethod(SystemConfigController.class, "saveGroup"));
    }

    private Method findMethod(Class<?> controller, String methodName) {
        return Arrays.stream(controller.getDeclaredMethods())
                .filter(method -> method.getName().equals(methodName))
                .findFirst()
                .orElseThrow();
    }

    private void assertUserIdRequestAttribute(Method method) {
        Parameter actorParameter = Arrays.stream(method.getParameters())
                .filter(parameter -> parameter.isAnnotationPresent(RequestAttribute.class))
                .findFirst()
                .orElseThrow(() -> new AssertionError(method.getName() + " 缺少 userId 请求属性"));

        RequestAttribute requestAttribute = actorParameter.getAnnotation(RequestAttribute.class);
        assertThat(requestAttribute.value()).isEqualTo("userId");
        assertThat(actorParameter.getType()).isEqualTo(Long.class);
    }

    @Test
    void participantRelationEntityMapsToTableWithAutoId() throws Exception {
        TableName tableName = BuKeyMatterParticipant.class.getAnnotation(TableName.class);
        assertThat(tableName).isNotNull();
        assertThat(tableName.value()).isEqualTo("bu_key_matter_participant");

        Field idField = BuKeyMatterParticipant.class.getDeclaredField("id");
        TableId tableId = idField.getAnnotation(TableId.class);
        assertThat(tableId).isNotNull();
        assertThat(tableId.type()).isEqualTo(IdType.AUTO);
    }

    @Test
    void participantMapperExtendsBaseMapper() {
        assertThat(BaseMapper.class.isAssignableFrom(BuKeyMatterParticipantMapper.class)).isTrue();
    }

    @Test
    void participantViewExposesIdentityFields() throws Exception {
        assertThat(BuKeyMatterParticipantView.class.getDeclaredField("userId").getType())
                .isEqualTo(Long.class);
        assertThat(BuKeyMatterParticipantView.class.getDeclaredField("username").getType())
                .isEqualTo(String.class);
        assertThat(BuKeyMatterParticipantView.class.getDeclaredField("realName").getType())
                .isEqualTo(String.class);
    }

    @Test
    void accessViewUsesPrimitiveSafeBooleans() throws Exception {
        assertThat(BuKeyMatterAccessView.class.getDeclaredField("canAccess").getType())
                .isEqualTo(boolean.class);
        assertThat(BuKeyMatterAccessView.class.getDeclaredField("canManageAll").getType())
                .isEqualTo(boolean.class);
        assertThat(BuKeyMatterAccessView.class.getDeclaredField("canFeedbackOwn").getType())
                .isEqualTo(boolean.class);
        assertThat(BuKeyMatterAccessView.class.getDeclaredField("canCreateOwn").getType())
                .isEqualTo(boolean.class);

        assertThat(BuKeyMatterAccessView.class.getConstructor()).isNotNull();
        assertThat(BuKeyMatterAccessView.class.getConstructor(boolean.class, boolean.class, boolean.class, boolean.class))
                .isNotNull();
    }

    @Test
    void forbiddenOperationExceptionExtendsRuntimeExceptionWithMessage() throws Exception {
        assertThat(RuntimeException.class.isAssignableFrom(ForbiddenOperationException.class)).isTrue();

        ForbiddenOperationException exception = ForbiddenOperationException.class
                .getConstructor(String.class)
                .newInstance("无权访问大事儿");
        assertThat(exception.getMessage()).isEqualTo("无权访问大事儿");
    }

    @Test
    void keyMatterRequestCarriesParticipantIds() throws Exception {
        assertThat(BuKeyMatterRequest.class.getDeclaredField("participantIds").getType())
                .isEqualTo(List.class);
    }

    @Test
    void keyMatterViewInitializesParticipantsNonNull() {
        assertThat(new BuKeyMatterView().getParticipants()).isNotNull();
    }

    @Test
    void forbiddenOperationExceptionMapsToHttp403() {
        Method handler = Arrays.stream(GlobalExceptionHandler.class.getDeclaredMethods())
                .filter(method -> method.isAnnotationPresent(ExceptionHandler.class))
                .filter(method -> Arrays.stream(method.getAnnotation(ExceptionHandler.class).value())
                        .anyMatch(type -> type.equals(ForbiddenOperationException.class)))
                .findFirst()
                .orElseThrow(() -> new AssertionError("缺少 ForbiddenOperationException 处理器"));

        ResponseStatus status = handler.getAnnotation(ResponseStatus.class);
        assertThat(status).isNotNull();
        assertThat(status.value()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(handler.getReturnType()).isEqualTo(Result.class);

        Result<Void> result = new GlobalExceptionHandler()
                .handleForbiddenOperationException(new ForbiddenOperationException("仅事项负责人可反馈周进度"));
        assertThat(result.getCode()).isEqualTo(403);
        assertThat(result.getMessage()).isEqualTo("仅事项负责人可反馈周进度");
    }

    @Test
    void v33MigrationCreatesParticipantRelationAndAccessPermissions() {
        String sql = readClasspathResource("db/migration/V33__add_key_matter_participants_and_access.sql");

        assertThat(sql)
                .contains(
                        "CREATE TABLE bu_key_matter_participant",
                        "UNIQUE KEY uk_key_matter_participant (key_matter_id, user_id)",
                        "INDEX idx_key_matter_participant_user (user_id)",
                        "FOREIGN KEY (key_matter_id) REFERENCES bu_key_matter(id) ON DELETE CASCADE",
                        "FOREIGN KEY (user_id) REFERENCES user(id)",
                        "utf8mb4_unicode_ci",
                        "INSERT IGNORE INTO bu_key_matter_participant (key_matter_id, user_id)",
                        "'bu:key-matter:view'",
                        "'bu:key-matter:feedback'",
                        "WHERE role.status = 1");
    }

    private String readClasspathResource(String path) {
        try (InputStream inputStream = getClass().getClassLoader().getResourceAsStream(path)) {
            assertThat(inputStream).as("classpath resource missing: %s", path).isNotNull();
            return new String(inputStream.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
