package com.team.briefing.personalize;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;

/**
 * Local, deterministic topic classifier used for preference/click personalization.
 *
 * <p>The topic ids intentionally match {@code desktop/lib/preferences.js}. Classification is
 * keyword based: ASCII words match whole lower-case tokens, while Chinese phrases and
 * multi-word English phrases match substrings. No model or remote service is involved.</p>
 */
@Component
public class TopicClassifier {

    public static final List<String> TOPIC_IDS = List.of(
            "ai", "dev", "product", "hardware", "science", "finance", "life");

    private static final Pattern LATIN_TOKEN = Pattern.compile("[a-z0-9]+");
    private static final Map<String, List<String>> KEYWORDS = buildKeywords();

    /**
     * Returns the topics found in the supplied article text. A missing title/summary/source is
     * treated as empty.
     */
    public Set<String> classify(String title, String summary, String source) {
        String text = ((title == null ? "" : title) + " "
                + (summary == null ? "" : summary) + " "
                + (source == null ? "" : source)).toLowerCase(Locale.ROOT);
        Set<String> tokens = new HashSet<>();
        Matcher matcher = LATIN_TOKEN.matcher(text);
        while (matcher.find()) {
            tokens.add(matcher.group());
        }
        Set<String> topics = new LinkedHashSet<>();
        for (Map.Entry<String, List<String>> entry : KEYWORDS.entrySet()) {
            for (String keyword : entry.getValue()) {
                if (matches(text, tokens, keyword)) {
                    topics.add(entry.getKey());
                    break;
                }
            }
        }
        return Collections.unmodifiableSet(topics);
    }

    public List<String> topicIds() {
        return TOPIC_IDS;
    }

    private static boolean matches(String text, Set<String> tokens, String keyword) {
        if (keyword.matches("[a-z0-9]+")) {
            return tokens.contains(keyword);
        }
        return text.contains(keyword);
    }

    private static Map<String, List<String>> buildKeywords() {
        Map<String, List<String>> map = new LinkedHashMap<>();
        map.put("ai", List.of(
                "ai", "artificial intelligence", "machine learning", "deep learning", "neural",
                "llm", "gpt", "chatgpt", "openai", "anthropic", "claude", "gemini", "deepseek",
                "agent", "agents", "copilot", "transformer", "multimodal", "generative",
                "人工智能", "大模型", "机器学习", "深度学习", "神经网络", "智能体", "多模态",
                "生成式", "提示词", "微调", "推理模型"));
        map.put("dev", List.of(
                "programming", "programmer", "developer", "developers", "code", "coding",
                "open source", "github", "git", "java", "javascript", "typescript", "python",
                "rust", "golang", "react", "vue", "node", "api", "sdk", "database", "sql",
                "framework", "docker", "kubernetes", "linux", "cli", "compiler", "debug",
                "编程", "开发", "开发者", "代码", "开源", "数据库", "框架", "调试", "编译",
                "算法", "程序员", "软件工程", "命令行", "前端", "后端"));
        map.put("product", List.of(
                "product", "startup", "business", "company", "funding", "venture", "strategy",
                "launch", "design", "ux", "ui", "saas", "growth", "management", "workflow",
                "产品", "创业", "商业", "公司", "融资", "战略", "设计", "用户体验", "增长",
                "运营", "管理", "工作"));
        map.put("hardware", List.of(
                "hardware", "chip", "chips", "gpu", "cpu", "smartphone", "laptop", "tablet",
                "device", "devices", "robot", "robotics", "autonomous", "sensor", "battery",
                "nvidia", "apple", "iphone", "android", "huawei", "xiaomi", "semiconductor",
                "硬件", "芯片", "手机", "电脑", "笔记本", "平板", "设备", "机器人", "自动驾驶",
                "传感器", "电池", "半导体", "英伟达", "苹果", "华为", "小米"));
        map.put("science", List.of(
                "science", "research", "paper", "study", "physics", "chemistry", "biology",
                "medicine", "space", "universe", "climate", "energy", "material", "gene",
                "quantum", "neuroscience", "科学", "研究", "论文", "实验", "物理", "化学",
                "生物", "医学", "太空", "宇宙", "气候", "能源", "材料", "基因", "量子", "神经科学"));
        map.put("finance", List.of(
                "finance", "financial", "stock", "stocks", "invest", "investing", "investment",
                "economy", "economic", "interest rate", "earnings", "revenue", "profit", "fund",
                "bank", "banking", "inflation", "ipo", "财经", "金融", "股票", "投资", "经济",
                "利率", "财报", "营收", "利润", "基金", "银行", "汇率", "油价", "通胀", "上市"));
        map.put("life", List.of(
                "life", "health", "productivity", "habit", "habits", "reading", "book", "books",
                "travel", "food", "recipe", "photography", "sleep", "psychology", "tutorial",
                "生活", "健康", "效率", "方法", "技巧", "阅读", "摄影", "旅行", "美食", "习惯",
                "工具", "家居", "运动", "睡眠", "心理", "教程"));
        Map<String, List<String>> immutable = new LinkedHashMap<>();
        for (Map.Entry<String, List<String>> entry : map.entrySet()) {
            immutable.put(entry.getKey(), List.copyOf(new ArrayList<>(entry.getValue())));
        }
        return Collections.unmodifiableMap(immutable);
    }
}
