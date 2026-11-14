package com.example.springharness.rag;

import com.example.springharness.service.MultiModelService;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;

/** A single-paper answer whose attached evidence is fetched and verified by the server. */
@Service
public class PaperQuestionService {
    public record Request(String question, String docId, String model) {}
    public record Response(String answer, List<EvidenceChunk> evidence, String rankMethod) {}

    private final RagService ragService;
    private final PaperSearchService searchService;
    private final MultiModelService models;

    public PaperQuestionService(RagService ragService, PaperSearchService searchService,
                                MultiModelService models) {
        this.ragService = ragService;
        this.searchService = searchService;
        this.models = models;
    }

    public Response ask(Request request) {
        if (request == null || request.question() == null || request.question().isBlank()
                || request.question().length() > 1000 || !ragService.hasPaper(request.docId())) {
            throw new IllegalArgumentException("Select an uploaded PDF and enter a question of 1..1000 characters");
        }
        var results = searchService.search(request.question(), List.of(request.docId()), 3);
        var paper = results.get(0);
        List<EvidenceChunk> evidence = new ArrayList<>();
        StringBuilder context = new StringBuilder();
        for (var hit : paper.hits()) {
            EvidenceChunk chunk = hit.evidence();
            EvidenceChunk stored = ragService.getEvidence(request.docId(), chunk.chunkId());
            if (stored == null || !stored.equals(chunk)) continue;
            evidence.add(chunk);
            String excerpt = chunk.content().replaceAll("\\s+", " ").trim();
            if (excerpt.length() > 700) excerpt = excerpt.substring(0, 700);
            context.append("\n[docId=").append(chunk.docId()).append(";pageNumber=")
                    .append(chunk.pageNumber()).append(";chunkId=").append(chunk.chunkId())
                    .append("] ").append(excerpt);
        }
        if (evidence.isEmpty()) return new Response("未找到充分证据。", List.of(), paper.rankMethod());
        String model = request.model() == null || request.model().isBlank() ? "qwen-plus" : request.model();
        String system = "你是单篇论文问答助手。只使用下面给出的原文片段回答；材料不足时写‘未找到充分证据’。"
                + "不得将用户偏好或外部论文元数据当作原文。回答简洁；不要自行生成 docId、页码或 chunkId，页面会展示服务器核对过的原文证据。\n"
                + context;
        var response = models.getChatModel(model).call(new Prompt(
                List.of(new SystemMessage(system), new UserMessage(request.question())),
                ChatOptions.builder().model(model).maxTokens(1200).build()));
        String answer = response.getResult().getOutput().getText();
        if (answer != null) {
            answer = answer.replaceAll("\\[[^\\]\\r\\n]*(?:docId|pageNumber|chunkId)[^\\]\\r\\n]*\\]", "").trim();
        }
        return new Response(answer == null || answer.isBlank() ? "未找到充分证据。" : answer,
                List.copyOf(evidence), paper.rankMethod());
    }
}
