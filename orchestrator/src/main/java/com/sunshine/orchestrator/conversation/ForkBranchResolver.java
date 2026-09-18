package com.sunshine.orchestrator.conversation;

import com.sunshine.common.core.exception.BizException;
import com.sunshine.orchestrator.exception.OrchestratorErrorCode;
import com.sunshine.orchestrator.sandbox.WorkspaceCheckoutService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

/**
 * task 分叉的 git 分支解析：新会话绑定独立 worktree（分支名 {PREFIX}{convId 前 8 位}），
 * 从源 checkout 的实时分支 tip 起，未提交改动不随之。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ForkBranchResolver {

    private static final String WORKSPACE_ROOT = "/workspace/";
    private static final String BRANCH_PREFIX = "fork-";
    private static final int BRANCH_ID_LENGTH = 8;

    private final WorkspaceCheckoutService workspaceCheckoutService;

    /** 创建分叉 worktree 分支，返回新会话绑定的 checkout 路径。 */
    public String resolve(String workspaceId, String sourceCheckoutPath,
                          String userId, String tenantId, String forkConvId) {
        if (!StringUtils.hasText(workspaceId)) {
            log.warn("[Fork] task 会话缺少 workspaceId，无法建立分支隔离 forkConv={}", forkConvId);
            throw new BizException(OrchestratorErrorCode.FORK_NOT_ALLOWED);
        }
        String branch = BRANCH_PREFIX + forkConvId.substring(0, BRANCH_ID_LENGTH);
        String fromRef = sourceBranch(workspaceId, sourceCheckoutPath, userId, tenantId);
        String checkoutId = workspaceCheckoutService.createWorktree(workspaceId, userId, tenantId, branch, fromRef);
        log.info("[Fork] worktree 分支就绪 workspace={} branch={} from={} checkout={}",
                workspaceId, branch, fromRef, checkoutId);
        return WORKSPACE_ROOT + checkoutId;
    }

    /** 源 checkout 的实时分支名；无 checkout / 分支为空 → null（createWorktree 回退裸库 HEAD）。 */
    private String sourceBranch(String workspaceId, String sourceCheckoutPath, String userId, String tenantId) {
        if (!StringUtils.hasText(sourceCheckoutPath)) {
            return null;
        }
        String sourceCheckoutId = sourceCheckoutPath.startsWith(WORKSPACE_ROOT)
                ? sourceCheckoutPath.substring(WORKSPACE_ROOT.length()).strip()
                : sourceCheckoutPath.strip();
        for (WorkspaceCheckoutService.CheckoutInfo info :
                workspaceCheckoutService.listCheckouts(workspaceId, userId, tenantId)) {
            if (sourceCheckoutId.equals(info.checkoutId()) && StringUtils.hasText(info.branch())) {
                return info.branch();
            }
        }
        return null;
    }
}
