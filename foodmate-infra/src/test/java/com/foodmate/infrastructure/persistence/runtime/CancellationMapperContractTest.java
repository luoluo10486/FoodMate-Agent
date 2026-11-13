package com.foodmate.infrastructure.persistence.runtime;

import static org.junit.jupiter.api.Assertions.assertTrue;

import com.foodmate.application.runtime.port.out.CancellationRepository.NewCancellation;
import java.lang.reflect.Method;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;
import org.junit.jupiter.api.Test;

/** 固化取消 drain 对账只处理活动 Run，并以持久化 deadline_at 作为超时事实。 */
class CancellationMapperContractTest {
    @Test
    void insertPersistsDeadline() throws Exception {
        Method method =
                CancellationMapper.class.getMethod("insertRequested", NewCancellation.class);
        String sql = String.join(" ", method.getAnnotation(Insert.class).value()).toLowerCase();

        assertTrue(sql.contains("deadline_at"));
        assertTrue(sql.contains("#{deadlineat}"));
    }

    @Test
    void drainScanUsesActiveStatusesAndPersistedDeadline() throws Exception {
        Method method = CancellationMapper.class.getMethod("findDrainExpired", int.class);
        String sql = String.join(" ", method.getAnnotation(Select.class).value()).toLowerCase();

        assertTrue(sql.contains("status in ('requested','dispatched','acknowledged')"));
        assertTrue(sql.contains("r.status not in ('completed','failed','cancelled','superseded')"));
        assertTrue(sql.contains("deadline_at<=current_timestamp"));
        assertTrue(sql.contains("order by c.deadline_at"));
    }

    @Test
    void failedTransitionIsConditionalOnAnActiveCancellation() throws Exception {
        Method method = CancellationMapper.class.getMethod("markFailed", long.class);
        String sql = String.join(" ", method.getAnnotation(Update.class).value()).toLowerCase();

        assertTrue(sql.contains("status='failed'"));
        assertTrue(sql.contains("where cancellation_id=#{cancellationid}"));
        assertTrue(sql.contains("status in ('requested','dispatched','acknowledged')"));
    }
}
