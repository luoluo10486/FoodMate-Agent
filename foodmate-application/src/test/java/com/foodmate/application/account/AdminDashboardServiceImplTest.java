package com.foodmate.application.account;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.when;

import com.foodmate.application.account.port.out.AdminDashboardRepository;
import com.foodmate.application.account.service.AdminDashboardService;
import com.foodmate.application.account.service.impl.AdminDashboardServiceImpl;
import java.math.BigDecimal;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

class AdminDashboardServiceImplTest {
    private AdminDashboardRepository store;
    private AdminDashboardService service;

    @BeforeEach
    void setUp() {
        store = Mockito.mock(AdminDashboardRepository.class);
        service = new AdminDashboardServiceImpl(store);
        when(store.overview())
                .thenReturn(new AdminDashboardRepository.Overview(0, BigDecimal.ZERO));
        when(store.modelUsageCount()).thenReturn(1L);
        when(store.knowledgeCount()).thenReturn(0L);
        when(store.runs()).thenReturn(List.of());
        when(store.toolCalls()).thenReturn(List.of());
        when(store.sqlAudits()).thenReturn(List.of());
        when(store.tools()).thenReturn(List.of());
        when(store.knowledge()).thenReturn(List.of());
        when(store.deleted()).thenReturn(List.of());
        when(store.operationAudits()).thenReturn(List.of());
    }

    @Test
    void mapsUsageModelVersionSnapshot() {
        when(store.usage())
                .thenReturn(
                        List.of(
                                new AdminDashboardRepository.UsageRow(
                                        "cloud_primary",
                                        "deepseek-v4",
                                        "composer",
                                        "42",
                                        new BigDecimal("0.0012"),
                                        120L,
                                        "success",
                                        "route-v2",
                                        "price-v3",
                                        "budget-v4",
                                        "eval-1",
                                        "prompt-v5",
                                        "rubric-v6")));

        AdminDashboardService.Usage row = service.dashboard().usage().getFirst();

        assertEquals("route-v2", row.routeVersion());
        assertEquals("price-v3", row.priceVersion());
        assertEquals("budget-v4", row.budgetPolicyVersion());
        assertEquals("eval-1", row.evalId());
        assertEquals("prompt-v5", row.promptVersion());
        assertEquals("rubric-v6", row.rubricVersion());
    }
}
