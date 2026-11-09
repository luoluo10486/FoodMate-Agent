package com.foodmate.application.knowledge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.foodmate.application.knowledge.service.KnowledgeDocumentParser;
import com.foodmate.shared.runtime.RuntimeException;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

class KnowledgeDocumentParserTest {
    private final KnowledgeDocumentParser parser = new KnowledgeDocumentParser();

    @Test
    void stripsFrontMatterAndNormalizesMarkdown() {
        String text =
                parser.parse(
                        "guide.md",
                        "---\ntitle: Guide\n---\n# Protein\n\nSafe text"
                                .getBytes(StandardCharsets.UTF_8));

        assertEquals("# Protein\n\nSafe text", text);
    }

    @Test
    void rejectsUnsupportedTypeAndInvalidEncoding() {
        RuntimeException unsupported =
                assertThrows(
                        RuntimeException.class,
                        () -> parser.parse("guide.exe", "text".getBytes(StandardCharsets.UTF_8)));
        RuntimeException invalidEncoding =
                assertThrows(
                        RuntimeException.class,
                        () -> parser.parse("guide.txt", new byte[] {(byte) 0xc3, (byte) 0x28}));

        assertEquals("RAG_DOCUMENT_TYPE_UNSUPPORTED", unsupported.code());
        assertEquals("RAG_TEXT_ENCODING_INVALID", invalidEncoding.code());
    }

    @Test
    void rejectsPersonalIdentifiersBeforeIndexing() {
        RuntimeException exception =
                assertThrows(
                        RuntimeException.class,
                        () ->
                                parser.parse(
                                        "guide.md",
                                        "Contact test@example.com for details"
                                                .getBytes(StandardCharsets.UTF_8)));

        assertEquals("RAG_PII_DETECTED", exception.code());
    }
}
