package com.foodmate.application.knowledge.service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 按标题、段落和句子边界生成可重复的知识分块及 embedding id。 */
public final class KnowledgeChunker {
    private static final Pattern HEADING = Pattern.compile("^(#{1,6})\\s+(.+?)\\s*#*\\s*$");
    private static final String SENTENCE_BREAKS = "。！？!?；;\\n";

    private final int maxCharacters;
    private final int targetCharacters;
    private final int overlapCharacters;

    public KnowledgeChunker(int maxCharacters, int targetCharacters, int overlapCharacters) {
        if (maxCharacters < 1 || maxCharacters > 1000)
            throw new IllegalArgumentException("maxCharacters must be between 1 and 1000");
        if (targetCharacters < 1 || overlapCharacters < 0)
            throw new IllegalArgumentException("chunk limits are invalid");
        this.maxCharacters = maxCharacters;
        this.targetCharacters = Math.min(targetCharacters, maxCharacters);
        this.overlapCharacters = Math.min(overlapCharacters, this.targetCharacters - 1);
    }

    /** 生成 chunk；同一文档、版本和正文始终得到相同的顺序与 ID。 */
    public List<Chunk> chunk(String text, long documentId, String version) {
        if (documentId <= 0 || version == null || version.isBlank())
            throw new IllegalArgumentException("document identity is invalid");
        String normalized =
                text == null ? "" : text.replace("\r\n", "\n").replace('\r', '\n').trim();
        if (normalized.isBlank()) throw new IllegalArgumentException("document text is blank");
        List<Section> sections = sections(normalized);
        List<Section> grouped = group(sections);
        List<Chunk> result = new ArrayList<>();
        for (Section section : grouped) {
            List<String> pieces = splitLong(section.content());
            String current = "";
            for (String piece : pieces) {
                if (current.isBlank()) {
                    current = piece;
                    continue;
                }
                String combined = current + "\n\n" + piece;
                if (combined.length() <= targetCharacters) {
                    current = combined;
                    continue;
                }
                result.add(new Chunk(section.path(), current));
                String overlap = tail(current);
                String candidate = overlap.isBlank() ? piece : overlap + "\n\n" + piece;
                current = candidate.length() <= maxCharacters ? candidate : piece;
            }
            if (!current.isBlank()) result.add(new Chunk(section.path(), current));
        }
        List<Chunk> numbered = new ArrayList<>();
        for (int index = 0; index < result.size(); index++) {
            Chunk value = result.get(index);
            numbered.add(
                    new Chunk(
                            index,
                            embeddingId(documentId, version, index),
                            value.sectionPath(),
                            value.text()));
        }
        return List.copyOf(numbered);
    }

    private List<Section> sections(String text) {
        List<Section> result = new ArrayList<>();
        List<Heading> headings = new ArrayList<>();
        List<String> paragraph = new ArrayList<>();
        String path = "";
        for (String line : text.split("\\n", -1)) {
            Matcher matcher = HEADING.matcher(line);
            if (matcher.matches()) {
                flush(result, paragraph, path);
                int level = matcher.group(1).length();
                String title = matcher.group(2).trim();
                while (!headings.isEmpty() && headings.getLast().level() >= level)
                    headings.removeLast();
                if (!title.isBlank()) headings.add(new Heading(level, title));
                path =
                        headings.stream()
                                .map(Heading::title)
                                .reduce((left, right) -> left + " > " + right)
                                .orElse("");
            } else if (!line.isBlank()) paragraph.add(line.stripTrailing());
            else flush(result, paragraph, path);
        }
        flush(result, paragraph, path);
        return result;
    }

    private void flush(List<Section> sections, List<String> paragraph, String path) {
        if (paragraph.isEmpty()) return;
        String value = String.join("\n", paragraph).trim();
        paragraph.clear();
        if (!value.isBlank()) sections.add(new Section(path, value));
    }

    private List<Section> group(List<Section> sections) {
        List<Section> grouped = new ArrayList<>();
        for (Section section : sections) {
            if (!grouped.isEmpty() && grouped.getLast().path().equals(section.path())) {
                Section previous = grouped.removeLast();
                grouped.add(
                        new Section(
                                previous.path(), previous.content() + "\n\n" + section.content()));
            } else grouped.add(section);
        }
        return grouped;
    }

    private List<String> splitLong(String value) {
        if (value.length() <= targetCharacters) return List.of(value);
        List<String> pieces = new ArrayList<>();
        String remaining = value;
        while (!remaining.isBlank()) {
            if (remaining.length() <= targetCharacters) {
                pieces.add(remaining.strip());
                break;
            }
            int limit = Math.min(targetCharacters, Math.min(maxCharacters, remaining.length()));
            int cut = preferredBreak(remaining, limit);
            String piece = remaining.substring(0, cut).strip();
            if (piece.isBlank()) {
                cut = limit;
                piece = remaining.substring(0, cut).strip();
            }
            pieces.add(piece);
            remaining = remaining.substring(cut).stripLeading();
        }
        return pieces.stream().filter(valuePart -> !valuePart.isBlank()).toList();
    }

    private int preferredBreak(String value, int limit) {
        int minimum = Math.max(1, (int) (limit * 0.55));
        for (int index = limit - 1; index >= minimum; index--)
            if (SENTENCE_BREAKS.indexOf(value.charAt(index)) >= 0) return index + 1;
        for (int index = limit - 1; index >= minimum; index--)
            if ("，,、".indexOf(value.charAt(index)) >= 0) return index + 1;
        int whitespace = value.lastIndexOf(' ', limit - 1);
        return whitespace >= minimum ? whitespace + 1 : limit;
    }

    private String tail(String value) {
        if (overlapCharacters <= 0) return "";
        return value.substring(Math.max(0, value.length() - overlapCharacters)).strip();
    }

    private String embeddingId(long documentId, String version, int sequence) {
        try {
            byte[] digest =
                    MessageDigest.getInstance("SHA-256")
                            .digest(
                                    (documentId + ":" + version + ":" + sequence)
                                            .getBytes(StandardCharsets.UTF_8));
            StringBuilder value = new StringBuilder("emb_");
            for (int index = 0; index < 16; index++)
                value.append(String.format("%02x", digest[index]));
            return value.toString();
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 is unavailable", exception);
        }
    }

    public record Chunk(int chunkNo, String embeddingId, String sectionPath, String text) {
        private Chunk(String sectionPath, String text) {
            this(-1, null, sectionPath, text);
        }
    }

    private record Heading(int level, String title) {}

    private record Section(String path, String content) {}
}
