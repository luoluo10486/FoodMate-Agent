package com.foodmate.application.runtime.engine;

/** Java Runtime 固定工作流节点的最小契约。节点只能返回预定义的下一个节点。 */
@FunctionalInterface
public interface RuntimeNode<T> {
    NodeResult<T> execute(RuntimeExecutionContext context);

    record NodeResult<T>(String nextNode, T value, boolean terminal) {}
}
