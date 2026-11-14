package com.example.springharness.controller;

import com.example.springharness.rag.EvidenceChunk;
import com.example.springharness.rag.PaperSearchService;
import com.example.springharness.rag.RagService;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/rag/papers")
public class PaperEvidenceController {
    private final RagService ragService;
    private final PaperSearchService searchService;

    public PaperEvidenceController(RagService ragService, PaperSearchService searchService) {
        this.ragService = ragService;
        this.searchService = searchService;
    }

    @GetMapping("/search")
    public ResponseEntity<?> search(@RequestParam String query,
                                    @RequestParam List<String> docIds,
                                    @RequestParam(defaultValue = "4") int topK) {
        try {
            return ResponseEntity.ok(searchService.search(query, docIds, topK));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
        }
    }

    @GetMapping("/{docId}/chunks/{chunkId}")
    public ResponseEntity<?> evidence(@PathVariable String docId, @PathVariable String chunkId) {
        try {
            EvidenceChunk evidence = ragService.getEvidence(docId, chunkId);
            return evidence == null ? ResponseEntity.notFound().build() : ResponseEntity.ok(evidence);
        } catch (IllegalArgumentException e) {
            return ResponseEntity.notFound().build();
        }
    }
}
