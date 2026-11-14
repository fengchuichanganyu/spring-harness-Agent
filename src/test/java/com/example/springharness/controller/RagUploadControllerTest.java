package com.example.springharness.controller;

import com.example.springharness.rag.DocumentInfo;
import com.example.springharness.rag.RagService;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.List;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class RagUploadControllerTest {
    @Test
    void pdfUploadReturnsItsDocumentIdentity() throws Exception {
        RagService rag = mock(RagService.class);
        when(rag.addDocument(any())).thenReturn(new DocumentInfo("a1b2c3d4", "sample.pdf", 8, 1,
                "2026-11-13", List.of("chunk-1")));
        var mvc = MockMvcBuilders.standaloneSetup(new RagController(rag)).build();
        mvc.perform(multipart("/rag/documents")
                        .file(new MockMultipartFile("file", "sample.pdf", "application/pdf", "%PDF-1.4".getBytes())))
                .andExpect(status().isOk()).andExpect(jsonPath("$.docId").value("a1b2c3d4"))
                .andExpect(jsonPath("$.chunkIds[0]").value("chunk-1"));
        verify(rag).addDocument(any());
    }
}
