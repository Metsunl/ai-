package com.team.briefing.web;

import com.team.briefing.domain.BriefingLatestData;
import com.team.briefing.domain.GenerationAccepted;
import com.team.briefing.domain.GenerationJob;
import com.team.briefing.service.BriefingQueryService;
import com.team.briefing.service.GenerationService;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/briefing")
public class BriefingController {

    private final BriefingQueryService queryService;
    private final GenerationService generationService;
    private final ObjectMapper objectMapper;

    public BriefingController(BriefingQueryService queryService,
            GenerationService generationService,
            ObjectMapper objectMapper) {
        this.queryService = queryService;
        this.generationService = generationService;
        this.objectMapper = objectMapper;
    }

    @GetMapping("/latest")
    public ApiEnvelope<BriefingLatestData> latest() {
        return ApiEnvelope.ok(queryService.getLatest());
    }

    @PostMapping("/generate")
    public ResponseEntity<ApiEnvelope<GenerationAccepted>> generate(HttpServletRequest request) throws IOException {
        requireEmptyJsonBody(request);
        GenerationJob job = generationService.enqueueManualJob();
        return ResponseEntity.status(HttpStatus.ACCEPTED)
                .contentType(MediaType.APPLICATION_JSON)
                .body(ApiEnvelope.ok(new GenerationAccepted(job.id(), "queued")));
    }

    @GetMapping("/jobs/{id}")
    public ApiEnvelope<GenerationJob> job(@PathVariable("id") String rawId) {
        long id = Ids.parsePositiveId(rawId);
        return ApiEnvelope.ok(generationService.getJob(id));
    }

    /**
     * The generate endpoint takes no business fields: the body may be absent, whitespace
     * only, or an empty JSON object. Anything else is rejected as INVALID_REQUEST.
     * The body is read regardless of Content-Type so clients that omit the header still work.
     */
    private void requireEmptyJsonBody(HttpServletRequest request) throws IOException {
        byte[] body = request.getInputStream().readAllBytes();
        if (body.length == 0) {
            return;
        }
        if (new String(body, StandardCharsets.UTF_8).isBlank()) {
            return;
        }
        JsonNode node;
        try {
            node = objectMapper.readValue(body, JsonNode.class);
        } catch (JsonProcessingException e) {
            throw ApiException.invalid("请求体必须为空对象");
        }
        if (node == null || !node.isObject() || node.size() > 0) {
            throw ApiException.invalid("请求体必须为空对象");
        }
    }
}
