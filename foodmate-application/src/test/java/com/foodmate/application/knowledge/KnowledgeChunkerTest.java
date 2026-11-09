package com.foodmate.application.knowledge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.foodmate.application.knowledge.service.KnowledgeChunker;
import java.util.List;
import org.junit.jupiter.api.Test;

class KnowledgeChunkerTest {
    @Test
    void keepsSectionPathAndStableEmbeddingIdentity() {
        KnowledgeChunker chunker = new KnowledgeChunker(40, 20, 4);
        String content = "# Nutrition\n\n## Protein\n\nProtein supports muscle recovery.";

        List<KnowledgeChunker.Chunk> first = chunker.chunk(content, 7, "v1");
        List<KnowledgeChunker.Chunk> second = chunker.chunk(content, 7, "v1");

        assertEquals(first, second);
        assertTrue(first.stream().allMatch(chunk -> chunk.text().length() <= 40));
        assertTrue(
                first.stream()
                        .anyMatch(chunk -> chunk.sectionPath().equals("Nutrition > Protein")));
        assertEquals("emb_", first.getFirst().embeddingId().substring(0, 4));
    }

    @Test
    void splitsLongTextWithoutEmptyChunks() {
        KnowledgeChunker chunker = new KnowledgeChunker(30, 12, 3);

        List<KnowledgeChunker.Chunk> chunks = chunker.chunk("a ".repeat(40), 9, "v2");

        assertTrue(chunks.size() > 1);
        assertTrue(chunks.stream().allMatch(chunk -> !chunk.text().isBlank()));
        assertTrue(chunks.stream().allMatch(chunk -> chunk.text().length() <= 30));
    }
}
