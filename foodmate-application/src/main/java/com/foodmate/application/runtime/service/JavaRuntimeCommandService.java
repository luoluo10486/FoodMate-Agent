package com.foodmate.application.runtime.service;

import com.foodmate.shared.runtime.V1CancelCommand;
import com.foodmate.shared.runtime.V1RunCommand;
import com.foodmate.shared.runtime.V1SkipCommand;
import com.foodmate.shared.runtime.V1ToolResult;

/** Java Agent Runtime 的 V1 命令执行端口。 */
public interface JavaRuntimeCommandService {
    Result dispatch(V1RunCommand command);

    Result cancel(V1CancelCommand command);

    Result skip(V1SkipCommand command);

    /** 接收 Java 工具网关回传的结果，并继续当前 Runtime 状态机。 */
    Result applyToolResult(V1ToolResult result);

    record Result(String runId, String dispatchId, int attempt, String status) {}
}
