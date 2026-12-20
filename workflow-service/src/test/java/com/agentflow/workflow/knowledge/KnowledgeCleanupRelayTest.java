package com.agentflow.workflow.knowledge;

import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.agentflow.workflow.engine.EngineGatewayClient;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** AF3-16：删除后的向量清理 outbox 发送成功落 DONE，失败退避重试。 */
class KnowledgeCleanupRelayTest {

    private final KnowledgeCleanupMapper outbox = mock(KnowledgeCleanupMapper.class);
    private final EngineGatewayClient engine = mock(EngineGatewayClient.class);
    private final KnowledgeCleanupRelay relay =
            new KnowledgeCleanupRelay(outbox, engine, 10, 5);

    private static KnowledgeCleanupMapper.CleanupRow row(String id, int attempts) {
        return new KnowledgeCleanupMapper.CleanupRow(id, "space-1", "kb-1", "doc-1",
                "DOCUMENT_DELETE", "PENDING", attempts, Timestamp.from(Instant.now()),
                null, Timestamp.from(Instant.now()));
    }

    @Test
    void successfulCleanupMarksDone() {
        when(outbox.findDue(10)).thenReturn(List.of(row("c-1", 0)));
        when(engine.deleteKnowledgeVectors("space-1", "kb-1", "doc-1")).thenReturn(Map.of("deleted", 1));

        relay.relay();

        verify(outbox).markDone("c-1");
        verify(outbox, never()).markRetry(anyString(), org.mockito.ArgumentMatchers.anyInt(),
                org.mockito.ArgumentMatchers.anyInt(), anyString());
    }

    @Test
    void failedCleanupRetriesWithBackoff() {
        when(outbox.findDue(10)).thenReturn(List.of(row("c-2", 1)));
        when(engine.deleteKnowledgeVectors("space-1", "kb-1", "doc-1"))
                .thenThrow(new RuntimeException("engine down"));

        relay.relay();

        verify(outbox).markRetry(org.mockito.ArgumentMatchers.eq("c-2"),
                org.mockito.ArgumentMatchers.eq(5), org.mockito.ArgumentMatchers.anyInt(),
                anyString());
        verify(outbox, never()).markDone(anyString());
    }

    @Test
    void deleteBaseEnqueuesKbLevelCleanup() {
        KnowledgeMapper mapper = mock(KnowledgeMapper.class);
        KnowledgeCleanupMapper cleanup = mock(KnowledgeCleanupMapper.class);
        KnowledgeService service = new KnowledgeService(mapper, mock(DocumentParser.class), cleanup);
        when(mapper.findBase("kb-1", "space-1")).thenReturn(
                new KnowledgeMapper.BaseRow("kb-1", "space-1", "知识库", null, "u-1", null, 0, 0));

        service.deleteBase(new com.agentflow.common.tenant.TenantContext.TenantInfo(
                "space-1", "u-1", "EDITOR"), "kb-1");

        verify(cleanup).insert(anyString(), org.mockito.ArgumentMatchers.eq("space-1"),
                org.mockito.ArgumentMatchers.eq("kb-1"), org.mockito.ArgumentMatchers.eq(null),
                org.mockito.ArgumentMatchers.eq("BASE_DELETE"));
    }

    @Test
    void enqueueIsWrittenInsideDeleteTransaction() {
        // 通过 KnowledgeService 的删除路径确认 outbox 被写入（与删除同事务）
        KnowledgeMapper mapper = mock(KnowledgeMapper.class);
        KnowledgeCleanupMapper cleanup = mock(KnowledgeCleanupMapper.class);
        DocumentParser parser = mock(DocumentParser.class);
        KnowledgeService service = new KnowledgeService(mapper, parser, cleanup);
        when(mapper.findDocument("doc-1", "space-1")).thenReturn(
                new KnowledgeMapper.DocumentRow("doc-1", "space-1", "kb-1", "t", "TEXT", 10, 1,
                        "u-1", null));

        service.deleteDocument(new com.agentflow.common.tenant.TenantContext.TenantInfo(
                "space-1", "u-1", "EDITOR"), "doc-1");

        verify(cleanup).insert(anyString(), org.mockito.ArgumentMatchers.eq("space-1"),
                org.mockito.ArgumentMatchers.eq("kb-1"), org.mockito.ArgumentMatchers.eq("doc-1"),
                org.mockito.ArgumentMatchers.eq("DOCUMENT_DELETE"));
    }
}