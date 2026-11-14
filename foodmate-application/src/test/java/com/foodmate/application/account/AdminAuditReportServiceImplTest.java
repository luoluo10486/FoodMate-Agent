package com.foodmate.application.account;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.when;

import com.foodmate.application.account.port.out.AdminAuditReportRepository;
import com.foodmate.application.account.port.out.AdminAuditReportRepository.DlqSummary;
import com.foodmate.application.account.port.out.AdminAuditReportRepository.FeedbackQualitySummary;
import com.foodmate.application.account.port.out.AdminAuditReportRepository.KnowledgeImportSummary;
import com.foodmate.application.account.port.out.AdminAuditReportRepository.ModelCostIntegritySummary;
import com.foodmate.application.account.port.out.AdminAuditReportRepository.OperationAuditSummary;
import com.foodmate.application.account.port.out.AdminAuditReportRepository.OutboxSummary;
import com.foodmate.application.account.service.AdminAuditReportService;
import com.foodmate.application.account.service.impl.AdminAuditReportServiceImpl;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

class AdminAuditReportServiceImplTest {
    private static final Instant STALE_AT = Instant.parse("2026-08-23T01:00:00Z");

    private AdminAuditReportRepository store;

    @BeforeEach
    void setUp() {
        store = Mockito.mock(AdminAuditReportRepository.class);
        when(store.operationAudits()).thenReturn(new OperationAuditSummary(0, 0, null));
        when(store.runtimeDispatchOutbox(anyInstant())).thenReturn(new OutboxSummary(0, 0, null));
        when(store.knowledgeIndexOutbox(anyInstant())).thenReturn(new OutboxSummary(0, 0, null));
        when(store.knowledgeVisibilityOutbox(anyInstant()))
                .thenReturn(new OutboxSummary(0, 0, null));
        when(store.agentRunSseOutbox(anyInstant())).thenReturn(new OutboxSummary(0, 0, null));
        when(store.knowledgeImports()).thenReturn(new KnowledgeImportSummary(0, 0, null));
        when(store.dlq()).thenReturn(new DlqSummary(0, 0, null));
        when(store.feedbackQuality(anyInstant()))
                .thenReturn(new FeedbackQualitySummary(0, 0, null));
        when(store.modelCostIntegrity())
                .thenReturn(new ModelCostIntegritySummary(0, 0, 0, 0, 0, null));
    }

    @Test
    void returnsPassedWhenAllOperationalFactsAreClean() {
        AdminAuditReportService.Report report = new AdminAuditReportServiceImpl(store).current();

        assertEquals("passed", report.status());
        assertEquals(9, report.checks().size());
        assertEquals(
                List.of(),
                report.checks().stream().flatMap(check -> check.reasonCodes().stream()).toList());
    }

    @Test
    void returnsAttentionWithStableReasonCodesAndNoPayload() {
        when(store.operationAudits()).thenReturn(new OperationAuditSummary(2, 1, STALE_AT));
        when(store.runtimeDispatchOutbox(anyInstant()))
                .thenReturn(new OutboxSummary(3, 0, STALE_AT));
        when(store.knowledgeImports()).thenReturn(new KnowledgeImportSummary(0, 4, STALE_AT));
        when(store.dlq()).thenReturn(new DlqSummary(1, 2, STALE_AT));

        AdminAuditReportService.Report report = new AdminAuditReportServiceImpl(store).current();

        assertEquals("attention", report.status());
        AdminAuditReportService.Check audit = report.checks().getFirst();
        assertEquals(
                List.of("PENDING_OPERATION_AUDIT", "FAILED_OPERATION_AUDIT"), audit.reasonCodes());
        AdminAuditReportService.Check dlq =
                report.checks().stream()
                        .filter(check -> "RUNTIME_DLQ".equals(check.code()))
                        .findFirst()
                        .orElseThrow();
        assertEquals(
                List.of("PENDING_DLQ_RECONCILIATION", "DLQ_NEEDS_ATTENTION"), dlq.reasonCodes());
    }

    @Test
    void returnsAttentionWhenFeedbackQualityThresholdIsReached() {
        when(store.feedbackQuality(anyInstant()))
                .thenReturn(new FeedbackQualitySummary(1, 3, STALE_AT));

        AdminAuditReportService.Report report =
                new AdminAuditReportServiceImpl(store, 15, 60, 3, 1).current();

        AdminAuditReportService.Check quality =
                report.checks().stream()
                        .filter(check -> "AGENT_FEEDBACK_QUALITY".equals(check.code()))
                        .findFirst()
                        .orElseThrow();
        assertEquals("attention", quality.status());
        assertEquals(1, quality.pendingCount());
        assertEquals(3, quality.failedCount());
        assertEquals(
                List.of("HIGH_RISK_FEEDBACK", "UNHELPFUL_FEEDBACK_THRESHOLD"),
                quality.reasonCodes());
        assertEquals(60, report.qualityWindowMinutes());
    }

    @Test
    void returnsAttentionForModelCostIntegrityIssues() {
        when(store.modelCostIntegrity())
                .thenReturn(new ModelCostIntegritySummary(2, 1, 3, 1, 1, STALE_AT));

        AdminAuditReportService.Report report = new AdminAuditReportServiceImpl(store).current();

        AdminAuditReportService.Check cost =
                report.checks().stream()
                        .filter(check -> "MODEL_COST_INTEGRITY".equals(check.code()))
                        .findFirst()
                        .orElseThrow();
        assertEquals("attention", cost.status());
        assertEquals(6, cost.pendingCount());
        assertEquals(2, cost.failedCount());
        assertEquals(
                List.of(
                        "MISSING_MODEL_TOKENS",
                        "MISSING_MODEL_PRICE",
                        "MISSING_MODEL_COST",
                        "INVALID_MODEL_COST",
                        "MODEL_CURRENCY_MISMATCH"),
                cost.reasonCodes());
        assertEquals(STALE_AT, cost.oldestAt());
    }

    @Test
    void rejectsUnsafeQualityConfiguration() {
        assertThrows(
                IllegalArgumentException.class,
                () -> new AdminAuditReportServiceImpl(store, 15, 0, 3, 1));
        assertThrows(
                IllegalArgumentException.class,
                () -> new AdminAuditReportServiceImpl(store, 15, 10_081, 3, 1));
        assertThrows(
                IllegalArgumentException.class,
                () -> new AdminAuditReportServiceImpl(store, 15, 60, 0, 1));
        assertThrows(
                IllegalArgumentException.class,
                () -> new AdminAuditReportServiceImpl(store, 15, 60, 3, 0));
    }

    @Test
    void rejectsUnsafeStaleThreshold() {
        assertThrows(
                IllegalArgumentException.class, () -> new AdminAuditReportServiceImpl(store, 0));
        assertThrows(
                IllegalArgumentException.class,
                () -> new AdminAuditReportServiceImpl(store, 1_441));
    }

    private static Instant anyInstant() {
        return Mockito.any(Instant.class);
    }
}
