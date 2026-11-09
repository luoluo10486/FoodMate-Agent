package com.foodmate.application.runtime.service;

import com.foodmate.shared.runtime.V1CancelCommand;
import com.foodmate.shared.runtime.V1RunCommand;
import com.foodmate.shared.runtime.V1SkipCommand;

/** Java Agent Runtime 的 V1 命令执行端口。 */
public interface JavaRuntimeCommandService {
    Result dispatch(V1RunCommand command);

    Result cancel(V1CancelCommand command);

    Result skip(V1SkipCommand command);

    record Result(String runId, String dispatchId, int attempt, String status) {}
}
