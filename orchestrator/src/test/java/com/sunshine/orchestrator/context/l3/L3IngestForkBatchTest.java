package com.sunshine.orchestrator.context.l3;

import com.sunshine.orchestrator.context.ContextProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import reactor.core.publisher.Mono;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class L3IngestForkBatchTest {

    @Mock
    private HistoryRagClient historyRagClient;
    @Mock
    private LLMSemanticExtractor semanticExtractor;

    private L3IngestService service;

    @BeforeEach
    void setUp() {
        ContextProperties props = new ContextProperties();
        service = new L3IngestService(props, historyRagClient, semanticExtractor);
        when(historyRagClient.upsert(any(), any(), any(), any(), any(), anyLong(), any(), any(), anyBoolean()))
                .thenReturn(Mono.empty());
    }

    @Test
    void taskScene_reattachesBodyUnderNewConvAndMsgIds() {
        service.ingestForkBatch("u1", "default", "conv-fork",
                List.of(new L3IngestService.ForkBody("m-new-1", "用户问题", 1000L, "task"),
                        new L3IngestService.ForkBody("m-new-2", "助手回答", 2000L, "task")));

        ArgumentCaptor<String> msgIds = ArgumentCaptor.forClass(String.class);
        verify(historyRagClient, times(2)).upsert(
                any(), any(), any(), msgIds.capture(), any(), anyLong(), any(), any(), anyBoolean());
        assertThat(msgIds.getAllValues()).containsExactly("m-new-1", "m-new-2");
    }

    @Test
    void chatScene_skipsBodyLayer() {
        service.ingestForkBatch("u1", "default", "conv-fork",
                List.of(new L3IngestService.ForkBody("m-new-1", "闲聊", 1000L, "chat")));

        verify(historyRagClient, never()).upsert(
                any(), any(), any(), any(), any(), anyLong(), any(), any(), anyBoolean());
    }

    @Test
    void emptyBodies_isNoop() {
        service.ingestForkBatch("u1", "default", "conv-fork", List.of());

        verify(historyRagClient, never()).upsert(
                any(), any(), any(), any(), any(), anyLong(), any(), any(), anyBoolean());
    }
}
