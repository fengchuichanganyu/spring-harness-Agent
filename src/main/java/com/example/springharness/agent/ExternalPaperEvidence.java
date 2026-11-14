package com.example.springharness.agent;

/** Evidence observed in a successful arXiv MCP result. Search only supplies metadata/abstract. */
public record ExternalPaperEvidence(String arxivId, String title, String authors,
                                    String sourceType, String content, String sourceUrl) {}
