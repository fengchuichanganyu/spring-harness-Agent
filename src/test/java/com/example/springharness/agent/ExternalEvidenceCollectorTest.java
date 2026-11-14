package com.example.springharness.agent;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class ExternalEvidenceCollectorTest {
    @Test
    void structuredMcpSearchResultPreservesIdentityAndAbstractOnly() {
        var collector = new ExternalEvidenceCollector();
        collector.acceptSearchOutput("{\"papers\":[{\"id\":\"2611.15945v1\",\"title\":\"Exact Title\","
                + "\"authors\":[\"First Author\",\"Second Author\"],\"abstract\":\"Abstract text\"}]}");
        assertEquals(1, collector.evidence().size());
        var paper = collector.evidence().get(0);
        assertEquals("2611.15945v1", paper.arxivId());
        assertEquals("Exact Title", paper.title());
        assertEquals("First Author, Second Author", paper.authors());
        assertEquals("abstract", paper.sourceType());
        assertEquals("https://arxiv.org/abs/2611.15945v1", paper.sourceUrl());
    }

    @Test
    void formattedMcpSearchResultIsNotMistakenForFullText() {
        var collector = new ExternalEvidenceCollector();
        collector.acceptSearchOutput("**Exact Title**\narXiv:2611.15945v1\nFirst Author\n\n> Summary only.\n\n"
                + "**Second Title**\narXiv:2611.15946v1\nSecond Author\n\n> Different abstract.\n");
        assertEquals(2, collector.evidence().size());
        assertEquals("abstract", collector.evidence().get(0).sourceType());
        assertEquals("Summary only.", collector.evidence().get(0).content());
        assertEquals("Different abstract.", collector.evidence().get(1).content());
    }

    @Test
    void UnidentifiedOrInventedCitationIsNotExternalEvidence() {
        var collector = new ExternalEvidenceCollector();
        collector.acceptSearchOutput("Here is a paper arXiv:2611.15945v1 with an invented table and page 3.");
        assertTrue(collector.evidence().isEmpty());
    }
}
