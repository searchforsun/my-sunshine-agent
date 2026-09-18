package com.sunshine.orchestrator.conversation;

import com.sunshine.common.core.exception.BizException;
import com.sunshine.orchestrator.sandbox.WorkspaceCheckoutService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class ForkBranchResolverTest {

    @Mock
    private WorkspaceCheckoutService workspaceCheckoutService;

    @Test
    void resolve_forksFromSourceBranchTip() {
        when(workspaceCheckoutService.listCheckouts("ws1", "u1", "default"))
                .thenReturn(List.of(new WorkspaceCheckoutService.CheckoutInfo(
                        "wt-source", "feature-a", "/workspace/wt-source", List.of())));
        when(workspaceCheckoutService.createWorktree("ws1", "u1", "default", "fork-abcdef12", "feature-a"))
                .thenReturn("wt-forked");

        ForkBranchResolver resolver = new ForkBranchResolver(workspaceCheckoutService);
        String path = resolver.resolve("ws1", "/workspace/wt-source", "u1", "default", "abcdef1234567890");

        assertThat(path).isEqualTo("/workspace/wt-forked");
    }

    @Test
    void resolve_missingSourceCheckout_fallsBackToHead() {
        when(workspaceCheckoutService.listCheckouts("ws1", "u1", "default")).thenReturn(List.of());
        when(workspaceCheckoutService.createWorktree("ws1", "u1", "default", "fork-abcdef12", null))
                .thenReturn("wt-forked");

        ForkBranchResolver resolver = new ForkBranchResolver(workspaceCheckoutService);
        String path = resolver.resolve("ws1", null, "u1", "default", "abcdef1234567890");

        assertThat(path).isEqualTo("/workspace/wt-forked");
    }

    @Test
    void resolve_blankWorkspace_rejected() {
        ForkBranchResolver resolver = new ForkBranchResolver(workspaceCheckoutService);

        assertThatThrownBy(() -> resolver.resolve(" ", "/workspace/wt-source", "u1", "default", "abcdef12"))
                .isInstanceOf(BizException.class);
    }
}
