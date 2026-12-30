package com.team.briefing.personalize;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

class TopicClassifierTest {

    private final TopicClassifier classifier = new TopicClassifier();

    @Test
    void topicIdsMatchTheRendererCatalogOrder() {
        assertTrue(List.of("ai", "dev", "product", "hardware", "science", "finance", "life")
                .equals(classifier.topicIds()));
    }

    @Test
    void classifiesEnglishArticlesByTopic() {
        assertTrue(classifier.classify("OpenAI releases new GPT model",
                "Anthropic and Google update Claude and Gemini", "Hacker News").contains("ai"));
        assertTrue(classifier.classify("Rust 1.90 released", "New compiler and cargo",
                "Hacker News").contains("dev"));
        assertTrue(classifier.classify("Nvidia unveils new GPU", "The chip will ship in laptops",
                "TechCrunch").contains("hardware"));
        assertTrue(classifier.classify("Startup raises funding for a new SaaS product",
                "The company will launch its design tool", "TechCrunch").contains("product"));
        assertTrue(classifier.classify("New study on climate", "Researchers publish paper about energy",
                "Science").contains("science"));
        assertTrue(classifier.classify("Stock market falls as interest rate rises",
                "Investors weigh earnings and inflation", "Finance").contains("finance"));
        assertTrue(classifier.classify("How to build a reading habit",
                "A simple productivity tutorial", "SSPAI").contains("life"));
    }

    @Test
    void classifiesChineseArticlesByTopic() {
        assertTrue(classifier.classify("OpenAI 发布新大模型", "支持多模态推理", "机器之心").contains("ai"));
        assertTrue(classifier.classify("开源数据库框架发布", "开发者关注代码性能", "掘金").contains("dev"));
        assertTrue(classifier.classify("新款手机搭载自研芯片", "电池与传感器同步升级", "科技媒体").contains("hardware"));
        assertTrue(classifier.classify("新研究论文讨论量化实验", "生命科学与气候", "科学网").contains("science"));
        assertTrue(classifier.classify("股票与基金投资观察", "市场关注财报和利率", "财经").contains("finance"));
        assertTrue(classifier.classify("提高阅读效率的方法", "健康睡眠习惯", "少数派").contains("life"));
    }

    @Test
    void shortLatinKeywordsMatchWholeTokensOnly() {
        Set<String> topics = classifier.classify("Said the rain was delayed", "The train was maintained", "News");
        assertTrue(topics.stream().noneMatch("ai"::equals));
    }

    @Test
    void supportsMultipleTopicsAndEmptyInput() {
        Set<String> topics = classifier.classify("Apple releases new GPU for AI models",
                "The device ships with a new chip", "TechCrunch");
        assertTrue(topics.contains("ai"));
        assertTrue(topics.contains("hardware"));
        assertTrue(classifier.classify(null, null, null).isEmpty());
        assertTrue(classifier.classify("", "", "").isEmpty());
    }
}
