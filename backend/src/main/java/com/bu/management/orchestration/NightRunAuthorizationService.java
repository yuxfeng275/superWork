package com.bu.management.orchestration;

import com.bu.management.entity.AiRun;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/**
 * 夜间批继续的唯一授权口径：触发入口、自动恢复、审批后直接接续共用。
 *
 * <p>定时来源同时要求令牌已配置、原 projectId:userId 组合仍被授权、目标账户当前仍是
 * 项目成员/负责人；手工 API run 按既有成员规则，不走定时名单。未知来源 fail closed，
 * 避免用大小写/空白变体把定时 run 降级成手工授权。
 */
@Service
@RequiredArgsConstructor
public class NightRunAuthorizationService {

    private final NightRunTargetValidator targetValidator;

    private final NightRunTargetPolicy targetPolicy;

    /** null 表示通过；返回人可读的拒绝原因。 */
    public String denial(AiRun run) {
        if (run.getProjectId() == null || run.getOwnerUserId() == null) {
            return "恢复拒绝：run 缺少项目或执行成员";
        }
        String source = run.getTriggerSource() == null ? "" : run.getTriggerSource().strip();
        if ("AUTOLOOP".equalsIgnoreCase(source)) {
            // 定时恢复必须复用触发入口的关闭条件：令牌未配置时整个定时入口就是关的。
            if (!targetPolicy.tokenConfigured()) {
                return "恢复拒绝：定时入口令牌未配置";
            }
            Set<String> targets;
            try {
                targets = targetPolicy.configuredTargets();
            } catch (IllegalArgumentException e) {
                return "恢复拒绝：定时授权组合配置非法";
            }
            if (targets.isEmpty()) {
                return "恢复拒绝：未配置定时授权组合";
            }
            if (!targets.contains(run.getProjectId() + ":" + run.getOwnerUserId())) {
                return "恢复拒绝：原定时授权组合已撤销";
            }
        } else if (!"API".equalsIgnoreCase(source)) {
            // AUTOLOOP 的大小写/空白变体走定时授权；未知来源不能降级成“手工 API”。
            return "恢复拒绝：未知触发来源，无法证明授权";
        }
        NightRunTargetValidator.TargetCheck check =
                targetValidator.validate(run.getOwnerUserId(), run.getProjectId(), null);
        return check.allowed() ? null : "恢复拒绝：" + check.message();
    }
}
