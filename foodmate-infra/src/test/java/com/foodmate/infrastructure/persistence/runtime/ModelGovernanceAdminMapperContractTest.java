package com.foodmate.infrastructure.persistence.runtime;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Arrays;
import java.util.stream.Stream;
import org.apache.ibatis.annotations.Select;
import org.junit.jupiter.api.Test;

class ModelGovernanceAdminMapperContractTest {
    @Test
    void usageAggregateKeepsVersionSnapshotDimensions() {
        String sql =
                Arrays.stream(ModelGovernanceAdminMapper.class.getDeclaredMethods())
                        .filter(method -> method.getName().equals("usage"))
                        .flatMap(method -> Stream.of(method.getAnnotation(Select.class)))
                        .map(Select::value)
                        .flatMap(Arrays::stream)
                        .reduce("", (left, right) -> left + " " + right)
                        .toLowerCase();

        assertTrue(sql.contains("route_version as routeversion"));
        assertTrue(sql.contains("price_version as priceversion"));
        assertTrue(sql.contains("budget_policy_version as budgetpolicyversion"));
        assertTrue(sql.contains("usage_json-&gt;&gt;'eval_id' as evalid"));
        assertTrue(sql.contains("usage_json-&gt;&gt;'prompt_version' as promptversion"));
        assertTrue(sql.contains("usage_json-&gt;&gt;'rubric_version' as rubricversion"));
    }
}
