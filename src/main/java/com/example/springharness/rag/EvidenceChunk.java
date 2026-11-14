package com.example.springharness.rag;

/** A persisted link from a vector chunk to its source document and PDF page. */
public record EvidenceChunk(
        String chunkId,
        String docId,
        String paperName,
        Integer pageNumber,
        Integer endPageNumber,
        String content
) {}
