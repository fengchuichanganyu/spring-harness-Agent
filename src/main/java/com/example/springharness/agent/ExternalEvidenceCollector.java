package com.example.springharness.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Parses only data actually returned by arxiv_search_papers; never upgrades abstracts to full text. */
public final class ExternalEvidenceCollector {
    private static final Pattern ID = Pattern.compile("[0-9]{4}\\.[0-9]{4,5}(?:v[1-9][0-9]*)?");
    private static final Pattern MARKDOWN = Pattern.compile(
            "(?m)^\\*\\*([^\\r\\n*]{2,300})\\*\\*\\RarXiv:([0-9]{4}\\.[0-9]{4,5}(?:v[1-9][0-9]*)?)[^\\r\\n]*\\R([^\\r\\n]+)");
    private final ObjectMapper mapper = new ObjectMapper();
    private final Map<String, ExternalPaperEvidence> evidence = new LinkedHashMap<>();

    public void acceptSearchOutput(String output) {
        if (output == null || output.isBlank()) return;
        try { walk(mapper.readTree(output)); }
        catch (Exception ignored) { parseMarkdown(output); }
    }

    private void walk(JsonNode node) {
        if (node == null || evidence.size() >= 5) return;
        if (node.isObject()) {
            String id = node.path("id").asText("");
            String title = node.path("title").asText("");
            if (ID.matcher(id).matches() && !title.isBlank()) {
                String authors = node.path("authors").isArray()
                        ? joinAuthors(node.path("authors")) : node.path("authors").asText("");
                String abstractText = node.path("abstract").asText("");
                add(id, title, authors, abstractText);
            }
            node.fields().forEachRemaining(field -> {
                if ("text".equals(field.getKey()) && field.getValue().isTextual())
                    parseMarkdown(field.getValue().asText());
                else if (field.getValue().isContainerNode()) walk(field.getValue());
            });
        } else if (node.isArray()) node.forEach(this::walk);
    }

    private static String joinAuthors(JsonNode authors) {
        List<String> names = new ArrayList<>();
        authors.forEach(author -> names.add(author.asText("")));
        return String.join(", ", names);
    }

    private void parseMarkdown(String output) {
        Matcher matcher = MARKDOWN.matcher(output);
        List<int[]> boundaries = new ArrayList<>();
        List<String[]> metadata = new ArrayList<>();
        while (matcher.find()) {
            boundaries.add(new int[] { matcher.start(), matcher.end() });
            metadata.add(new String[] { matcher.group(2), matcher.group(1), matcher.group(3) });
        }
        for (int i = 0; i < boundaries.size() && evidence.size() < 5; i++) {
            int abstractStart = boundaries.get(i)[1];
            int abstractEnd = i + 1 < boundaries.size() ? boundaries.get(i + 1)[0] : output.length();
            String rest = output.substring(abstractStart, abstractEnd);
            Matcher quoted = Pattern.compile("(?m)^>\\s?(.*)$").matcher(rest);
            StringBuilder abstractText = new StringBuilder();
            while (quoted.find() && abstractText.length() < 1800) {
                if (abstractText.length() > 0) abstractText.append(' ');
                abstractText.append(quoted.group(1));
            }
            String[] fields = metadata.get(i);
            add(fields[0], fields[1], fields[2], abstractText.toString());
        }
    }

    private void add(String id, String title, String authors, String abstractText) {
        if (!ID.matcher(id).matches() || title.isBlank()) return;
        String content = abstractText == null ? "" : abstractText.trim();
        if (content.length() > 1600) content = content.substring(0, 1600);
        evidence.putIfAbsent(id, new ExternalPaperEvidence(id, title.trim(), authors.trim(),
                content.isBlank() ? "metadata" : "abstract", content,
                "https://arxiv.org/abs/" + id));
    }

    public List<ExternalPaperEvidence> evidence() { return List.copyOf(evidence.values()); }
}
