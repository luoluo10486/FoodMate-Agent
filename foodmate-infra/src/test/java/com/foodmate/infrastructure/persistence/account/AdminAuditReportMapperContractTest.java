package com.foodmate.infrastructure.persistence.account;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Arrays;
import java.util.stream.Stream;
import org.apache.ibatis.annotations.Select;
import org.junit.jupiter.api.Test;

class AdminAuditReportMapperContractTest {
    @Test
    void reportQueriesAreAggregateOnlyAndDoNotSelectPayloadColumns() {
        String sql =
                Arrays.stream(AdminAuditReportMapper.class.getDeclaredMethods())
                        .flatMap(method -> Stream.of(method.getAnnotation(Select.class)))
                        .map(Select::value)
                        .flatMap(Arrays::stream)
                        .reduce("", (left, right) -> left + " " + right)
                        .toLowerCase();

        assertTrue(sql.contains("count(*)"));
        assertTrue(sql.contains("operation_audits"));
        assertTrue(sql.contains("runtime_message_dlq"));
        assertTrue(sql.contains("agent_feedback"));
        assertTrue(sql.contains("high_risk"));
        assertTrue(sql.contains("helpful"));
        assertTrue(sql.contains("created_at>=#{since}"));
        assertTrue(sql.contains("model_usage_logs"));
        assertTrue(sql.contains("model_price_versions"));
        assertTrue(sql.contains("status in ('success','degraded')"));
        assertTrue(sql.contains("usage_json->>'input_tokens'"));
        assertTrue(sql.contains("usage_json->>'currency'"));
        assertTrue(sql.contains("missing_token_count"));
        assertTrue(sql.contains("missing_price_count"));
        assertTrue(sql.contains("currency_mismatch_count"));
        assertFalse(sql.contains("raw_payload_json"));
        assertFalse(sql.contains("last_error"));
        assertFalse(sql.contains("request_json"));
        assertFalse(sql.contains("response_json"));
    }
}
