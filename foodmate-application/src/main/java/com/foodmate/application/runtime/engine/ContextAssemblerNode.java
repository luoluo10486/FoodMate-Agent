package com.foodmate.application.runtime.engine;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

/** 只暴露授权上下文的来源标识，避免把敏感内容写入运行事件。 */
public final class ContextAssemblerNode implements RuntimeNode<ObjectNode> {
    private final ObjectMapper mapper = new ObjectMapper();

    @Override
    public NodeResult<ObjectNode> execute(RuntimeExecutionContext context) {
        ObjectNode sourceIds = mapper.createObjectNode();
        sourceIds.putArray("message_id").add(context.command().message().messageId());
        sourceIds.putArray("summary_id");
        sourceIds.putArray("memory_id");
        sourceIds.putArray("citation_id");
        ObjectNode payload = mapper.createObjectNode();
        payload.set("source_ids", sourceIds);
        return new NodeResult<>("execution", payload, false);
    }
}
