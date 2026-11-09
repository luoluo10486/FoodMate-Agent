package com.foodmate.application.knowledge.service;

import com.foodmate.shared.runtime.RuntimeException;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;
import org.apache.tika.exception.TikaException;
import org.apache.tika.metadata.Metadata;
import org.apache.tika.metadata.TikaCoreProperties;
import org.apache.tika.parser.AutoDetectParser;
import org.apache.tika.sax.BodyContentHandler;
import org.xml.sax.SAXException;

/** 使用 Tika 提取受支持文档的纯文本，并在进入索引前执行安全边界校验。 */
public final class KnowledgeDocumentParser {
    private static final Set<String> SUPPORTED_SUFFIXES = Set.of(".md", ".txt", ".pdf", ".docx");
    private static final Pattern EMAIL =
            Pattern.compile(
                    "(?i)(?<![A-Za-z0-9._%+-])[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}(?![A-Za-z0-9.-])");
    private static final Pattern MOBILE = Pattern.compile("(?<!\\d)1[3-9]\\d{9}(?!\\d)");
    private static final Pattern CHINA_ID =
            Pattern.compile(
                    "(?<!\\d)[1-9]\\d{5}(?:19|20)\\d{2}(?:0[1-9]|1[0-2])"
                            + "(?:0[1-9]|[12]\\d|3[01])\\d{3}[\\dXx](?!\\d)");
    private static final Set<String> UNSAFE_PDF_MARKERS =
            Set.of("/javascript", "/openaction", "/aa", "/launch", "/uri");
    private static final int MAX_EXTRACTED_CHARACTERS = 4_000_000;

    private final AutoDetectParser parser = new AutoDetectParser();

    /** 提取并清理文档文本；失败时抛出带稳定错误码的 Runtime 异常。 */
    public String parse(String filename, byte[] content) {
        String safeFilename = filename == null ? "" : filename.trim();
        if (safeFilename.isBlank()) throw failure("RAG_FILENAME_INVALID", "filename is blank");
        if (content == null || content.length == 0)
            throw failure("RAG_EMPTY_DOCUMENT", "document is empty");
        String suffix = suffix(safeFilename);
        if (!SUPPORTED_SUFFIXES.contains(suffix))
            throw failure("RAG_DOCUMENT_TYPE_UNSUPPORTED", "unsupported knowledge document type");
        validateSignature(suffix, content);
        String extracted =
                ".md".equals(suffix) || ".txt".equals(suffix)
                        ? decodeUtf8(content)
                        : extractWithTika(safeFilename, content);
        String normalized = normalizeMarkdownFrontMatter(extracted);
        if (normalized.isBlank())
            throw failure("RAG_EMPTY_DOCUMENT", "document has no indexable text");
        if (normalized.length() > MAX_EXTRACTED_CHARACTERS)
            throw failure("RAG_DOCUMENT_TOO_LARGE", "extracted document text is too large");
        if (EMAIL.matcher(normalized).find()
                || MOBILE.matcher(normalized).find()
                || CHINA_ID.matcher(normalized).find())
            throw failure("RAG_PII_DETECTED", "document contains a personal identifier");
        return normalized;
    }

    private String extractWithTika(String filename, byte[] content) {
        BodyContentHandler handler = new BodyContentHandler(MAX_EXTRACTED_CHARACTERS);
        Metadata metadata = new Metadata();
        metadata.set(TikaCoreProperties.RESOURCE_NAME_KEY, filename);
        try (InputStream input = new ByteArrayInputStream(content)) {
            parser.parse(input, handler, metadata);
            return handler.toString().trim();
        } catch (IOException | SAXException | TikaException exception) {
            throw failure(
                    "RAG_DOCUMENT_PARSE_FAILED", "document could not be parsed safely", exception);
        }
    }

    private void validateSignature(String suffix, byte[] content) {
        if (".pdf".equals(suffix)) {
            if (!startsWith(content, "%PDF-"))
                throw failure("RAG_FILE_SIGNATURE_INVALID", "PDF signature is invalid");
            String raw = new String(content, StandardCharsets.ISO_8859_1).toLowerCase(Locale.ROOT);
            if (UNSAFE_PDF_MARKERS.stream().anyMatch(raw::contains))
                throw failure("RAG_PDF_UNSAFE", "PDF contains an executable or external action");
        }
        if (".docx".equals(suffix)) {
            if (!startsWith(content, new byte[] {'P', 'K', 3, 4}))
                throw failure("RAG_FILE_SIGNATURE_INVALID", "DOCX signature is invalid");
            String raw = new String(content, StandardCharsets.ISO_8859_1);
            if (raw.contains("vbaProject.bin") || raw.contains("word/embeddings/"))
                throw failure("RAG_DOCX_UNSAFE", "DOCX macro or embedded object is not allowed");
        }
    }

    private String decodeUtf8(byte[] content) {
        try {
            return StandardCharsets.UTF_8
                    .newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(content))
                    .toString()
                    .trim();
        } catch (CharacterCodingException exception) {
            throw failure("RAG_TEXT_ENCODING_INVALID", "text document must be UTF-8", exception);
        }
    }

    private String normalizeMarkdownFrontMatter(String text) {
        String normalized =
                text == null ? "" : text.replace("\r\n", "\n").replace('\r', '\n').trim();
        if (!normalized.startsWith("---\n")) return normalized;
        int end = normalized.indexOf("\n---", 4);
        return end < 0 ? normalized : normalized.substring(end + 4).trim();
    }

    private String suffix(String filename) {
        int dot = filename.lastIndexOf('.');
        return dot < 0 ? "" : filename.substring(dot).toLowerCase(Locale.ROOT);
    }

    private boolean startsWith(byte[] value, String prefix) {
        return startsWith(value, prefix.getBytes(StandardCharsets.ISO_8859_1));
    }

    private boolean startsWith(byte[] value, byte[] prefix) {
        if (value.length < prefix.length) return false;
        for (int index = 0; index < prefix.length; index++)
            if (value[index] != prefix[index]) return false;
        return true;
    }

    private RuntimeException failure(String code, String message) {
        return new RuntimeException(code, message);
    }

    private RuntimeException failure(String code, String message, Throwable cause) {
        RuntimeException failure = new RuntimeException(code, message);
        failure.initCause(cause);
        return failure;
    }
}
