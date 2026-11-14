package com.foodmate.api.controller;

import static org.assertj.core.api.Assertions.assertThat;

import com.foodmate.api.controller.runtime.RuntimeGatewayController;
import com.foodmate.api.controller.runtime.RuntimeProposalController;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.ApplicationContext;
import org.springframework.test.context.TestPropertySource;

/** 默认不装配 legacy HTTP Runtime/Proposal 兼容入口。 */
@WebMvcTest(controllers = {RuntimeGatewayController.class, RuntimeProposalController.class})
@TestPropertySource(properties = "foodmate.runtime.legacy-http.enabled=false")
class RuntimeLegacyHttpGuardTest {
    @Autowired private ApplicationContext applicationContext;

    @Test
    void legacyHttpControllersAreNotRegisteredByDefault() {
        assertThat(applicationContext.getBeansOfType(RuntimeGatewayController.class)).isEmpty();
        assertThat(applicationContext.getBeansOfType(RuntimeProposalController.class)).isEmpty();
    }
}
