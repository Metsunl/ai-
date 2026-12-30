package com.team.briefing.pipeline;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class TitleSimilarityTest {

    @Test
    void normalizeKeepsLettersAndDigitsOnly() {
        assertEquals("openai发布gpt5", TitleSimilarity.normalize("OpenAI 发布 GPT-5！"));
        assertEquals("openai发布gpt5", TitleSimilarity.normalize("  OpenAI　发布　ＧＰＴ-５  "));
        assertEquals("", TitleSimilarity.normalize("!!! ---"));
        assertEquals("", TitleSimilarity.normalize(null));
    }

    @Test
    void detectsSimilarTitlesAcrossFormattingAndSiteSuffixes() {
        assertTrue(TitleSimilarity.isSimilar(
                "OpenAI releases new GPT model for developers",
                "OpenAI releases new GPT model for developers | TechCrunch"));
        assertTrue(TitleSimilarity.isSimilar(
                "OpenAI releases new GPT model for developers",
                "openai releases new gpt model for developers!"));
        assertTrue(TitleSimilarity.isSimilar(
                "示例项目发布离线优先的桌面笔记工具",
                "示例项目发布离线优先的桌面笔记工具 - 少数派"));
        assertTrue(TitleSimilarity.isSimilar(
                "少数派独立文章：桌面效率工具推荐",
                "少数派独立文章：桌面效率工具推荐｜少数派"));
        assertTrue(TitleSimilarity.isSimilar("Breaking AI news", "Breaking AI news"));
        // Same words in a different order are still the same story.
        assertTrue(TitleSimilarity.isSimilar(
                "OpenAI releases GPT-5 for developers",
                "OpenAI GPT-5 releases developers for"));
    }

    @Test
    void differentVersionsAndModelsAreNotSimilar() {
        // Different Windows version numbers.
        assertFalse(TitleSimilarity.isSimilar(
                "Microsoft releases Windows 11 update",
                "Microsoft releases Windows 10 update"));
        assertFalse(TitleSimilarity.isSimilar(
                "Windows 11 update",
                "Windows 10 update"));
        // Different chip model tokens.
        assertFalse(TitleSimilarity.isSimilar(
                "Apple announces new MacBook Pro with M5 chip",
                "Apple announces new MacBook Pro with M4 chip"));
        // "GPT-5" vs "GPT-5 mini": trailing variant qualifier after a model token.
        assertFalse(TitleSimilarity.isSimilar(
                "OpenAI releases GPT-5",
                "OpenAI releases GPT-5 mini"));
        // Other version/qualifier variants.
        assertFalse(TitleSimilarity.isSimilar(
                "OpenAI releases GPT-5",
                "OpenAI releases GPT-5.1"));
        assertFalse(TitleSimilarity.isSimilar(
                "Apple announces iPhone 16",
                "Apple announces iPhone 16 Pro"));
    }

    @Test
    void unrelatedOrEmptyTitlesAreNotSimilar() {
        assertFalse(TitleSimilarity.isSimilar(
                "示例项目发布离线优先的桌面笔记工具",
                "研究团队公开轻量级摘要模型评测结果"));
        assertFalse(TitleSimilarity.isSimilar(
                "OpenAI releases new GPT model for developers",
                "Local weather forecast for Chengdu this weekend"));
        assertFalse(TitleSimilarity.isSimilar("A", "B"));
        assertFalse(TitleSimilarity.isSimilar("", "anything"));
        assertFalse(TitleSimilarity.isSimilar(null, "anything"));
    }
}
