package com.team.briefing.summarize;

/**
 * Safe summarization failure. Messages never contain response bodies, prompts, API keys,
 * request URLs or local paths; raw causes are intentionally not chained.
 */
public class LlmException extends RuntimeException {

    public static final String GENERATION_FAILED = "AI 摘要生成失败";

    public LlmException() {
        super(GENERATION_FAILED);
    }

    public LlmException(String message) {
        super(message == null || message.isBlank() ? GENERATION_FAILED : message);
    }
}
