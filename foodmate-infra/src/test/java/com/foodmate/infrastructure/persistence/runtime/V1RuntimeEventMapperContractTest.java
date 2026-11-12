package com.foodmate.infrastructure.persistence.runtime;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Method;
import org.apache.ibatis.annotations.Insert;
import org.junit.jupiter.api.Test;

/** 固化模型用量写入使用逻辑模型调用 ID，不使用事件 envelope request_id。 */
class V1RuntimeEventMapperContractTest {
    @Test
    void usageInsertUsesStableModelCallRequestId() throws Exception {
        Method method = V1RuntimeEventMapper.class.getMethod("insertUsage", parameterTypes());
        String sql = String.join(" ", method.getAnnotation(Insert.class).value()).toLowerCase();

        assertTrue(sql.contains("#{requestid}"));
        assertTrue(sql.contains("#{traceid}"));
        assertTrue(sql.contains("on conflict (request_id) do nothing"));
        assertFalse(sql.contains("#{event.requestid}"));
        assertFalse(sql.contains("#{event.traceid}"));
    }

    private static Class<?>[] parameterTypes() {
        return new Class<?>[] {
            long.class,
            String.class,
            String.class,
            String.class,
            String.class,
            String.class,
            String.class,
            Integer.class,
            java.math.BigDecimal.class,
            String.class,
            String.class,
            String.class,
            String.class
        };
    }
}
