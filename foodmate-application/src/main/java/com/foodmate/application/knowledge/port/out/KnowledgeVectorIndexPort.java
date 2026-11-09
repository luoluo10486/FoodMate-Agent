package com.foodmate.application.knowledge.port.out;

import java.util.List;

/** Java 知识 Worker 使用的向量索引端口；Milvus 或本地索引均在 infra 实现。 */
public interface KnowledgeVectorIndexPort extends KnowledgeSearchPort {
    /** 幂等替换一个文档版本的全部向量和元数据。 */
    void upsert(
            String title,
            long documentId,
            String version,
            String embeddingFingerprint,
            List<IndexedChunk> chunks);

    /** 更新一个文档版本的检索可见性。 */
    void updateVisibility(
            long documentId, String version, String visibility, boolean currentVersion);

    /** 删除一个文档版本并返回可审计的确认事实。 */
    DeletionResult deleteDocument(long documentId, String version);

    record IndexedChunk(
            int chunkNo, String embeddingId, String sectionPath, String text, List<Double> vector) {
        public IndexedChunk {
            if (chunkNo < 0 || embeddingId == null || embeddingId.isBlank())
                throw new IllegalArgumentException("indexed chunk identity is invalid");
            if (text == null || text.isBlank() || vector == null || vector.isEmpty())
                throw new IllegalArgumentException("indexed chunk payload is invalid");
            if (embeddingId.length() > 128 || sectionPath == null || sectionPath.length() > 255)
                throw new IllegalArgumentException("indexed chunk metadata is invalid");
            vector = List.copyOf(vector);
        }
    }

    record DeletionResult(String backend, int deletedCount, boolean verifiedAbsent) {}
}
