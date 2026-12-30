package com.team.briefing.config;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Runtime configuration bound from {@code briefing.*}.
 *
 * <p>{@code dataDir} and {@code fixturesDir} are populated from {@code BRIEFING_DATA_DIR} /
 * {@code BRIEFING_FIXTURES_DIR} in {@code application.yml}; blank values fall back to the
 * defaults below. {@code offline} defaults to {@code true} (offline demo); setting it to
 * {@code false} enables online collection configured under {@code briefing.collector}.</p>
 */
@ConfigurationProperties(prefix = "briefing")
public class BriefingProperties {

    private String dataDir = "";
    private String fixturesDir = "";
    private String logsDir = "";
    private boolean offline = true;
    private Collector collector = new Collector();
    private Llm llm = new Llm();
    private Scheduler scheduler = new Scheduler();

    /**
     * Data directory holding {@code data.db}. Empty means {@code %APPDATA%/briefing-card}
     * on Windows, or {@code ~/.briefing-card} when APPDATA is unavailable.
     */
    public Path resolveDataDir() {
        String raw = dataDir;
        if (raw == null || raw.isBlank()) {
            String appData = System.getenv("APPDATA");
            if (appData != null && !appData.isBlank()) {
                raw = Path.of(appData, "briefing-card").toString();
            } else {
                raw = Path.of(System.getProperty("user.home", "."), ".briefing-card").toString();
            }
        }
        return Path.of(raw).toAbsolutePath().normalize();
    }

    public Path resolveDbFile() {
        return resolveDataDir().resolve("data.db");
    }

    /**
     * Directory holding JSONL run logs ({@code run-YYYY-MM-DD.jsonl}). Empty falls back
     * to {@code <data-dir>/logs}.
     */
    public Path resolveLogsDir() {
        String raw = logsDir;
        if (raw == null || raw.isBlank()) {
            return resolveDataDir().resolve("logs");
        }
        return Path.of(raw).toAbsolutePath().normalize();
    }

    public String getDataDir() {
        return dataDir;
    }

    public void setDataDir(String dataDir) {
        this.dataDir = dataDir;
    }

    public String getFixturesDir() {
        return fixturesDir;
    }

    public void setFixturesDir(String fixturesDir) {
        this.fixturesDir = fixturesDir;
    }

    public boolean isOffline() {
        return offline;
    }

    public void setOffline(boolean offline) {
        this.offline = offline;
    }

    public Collector getCollector() {
        return collector;
    }

    public void setCollector(Collector collector) {
        this.collector = collector;
    }

    public String getLogsDir() {
        return logsDir;
    }

    public void setLogsDir(String logsDir) {
        this.logsDir = logsDir;
    }

    public Llm getLlm() {
        return llm;
    }

    public void setLlm(Llm llm) {
        this.llm = llm;
    }

    public Scheduler getScheduler() {
        return scheduler;
    }

    public void setScheduler(Scheduler scheduler) {
        this.scheduler = scheduler;
    }

    /**
     * OpenAI-compatible summarization settings ({@code briefing.llm.*}). The API key is
     * intentionally not a configuration field here: it is resolved only from the
     * environment/properties {@code BRIEFING_LLM_API_KEY} (fallback {@code DEEPSEEK_API_KEY}).
     */
    public static class Llm {

        public static final double MIN_TEMPERATURE = 0.0;
        public static final double MAX_TEMPERATURE = 2.0;
        public static final double DEFAULT_TEMPERATURE = 0.2;

        private boolean enabled = true;
        private String baseUrl = "https://api.deepseek.com";
        private String model = "deepseek-chat";
        private long timeoutMs = 20000;
        private double temperature = DEFAULT_TEMPERATURE;
        private String promptPath = "prompts/morning.txt";

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        public String getBaseUrl() {
            return baseUrl;
        }

        public void setBaseUrl(String baseUrl) {
            this.baseUrl = baseUrl;
        }

        public String getModel() {
            return model;
        }

        public void setModel(String model) {
            this.model = model;
        }

        public long getTimeoutMs() {
            return timeoutMs;
        }

        public void setTimeoutMs(long timeoutMs) {
            this.timeoutMs = timeoutMs;
        }

        /** LLM sampling temperature, default 0.2. */
        public double getTemperature() {
            return temperature;
        }

        /**
         * Sets the sampling temperature, clamped to the valid OpenAI-compatible range
         * [0.0, 2.0]; {@code NaN} falls back to the default 0.2 (infinities clamp to the
         * nearest bound).
         */
        public void setTemperature(double temperature) {
            if (Double.isNaN(temperature)) {
                this.temperature = DEFAULT_TEMPERATURE;
            } else {
                this.temperature = Math.max(MIN_TEMPERATURE, Math.min(MAX_TEMPERATURE, temperature));
            }
        }

        public String getPromptPath() {
            return promptPath;
        }

        public void setPromptPath(String promptPath) {
            this.promptPath = promptPath;
        }
    }

    /** Scheduling and catch-up switch ({@code briefing.scheduler.enabled}). */
    public static class Scheduler {

        private boolean enabled = true;

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }
    }

    /** Online collection settings ({@code briefing.collector.*}). */
    public static class Collector {

        private long timeoutMs = 8000;
        private long maxBodyBytes = 4L * 1024 * 1024;
        private int maxRedirects = 5;
        private int maxItemsPerSource = 5;
        private int summaryMaxLength = 300;
        private Weather weather = new Weather();
        private Rss rss = new Rss();

        public long getTimeoutMs() {
            return timeoutMs;
        }

        public void setTimeoutMs(long timeoutMs) {
            this.timeoutMs = timeoutMs;
        }

        /** Maximum response body size in bytes (default 4 MB); streams are cut off beyond it. */
        public long getMaxBodyBytes() {
            return maxBodyBytes;
        }

        public void setMaxBodyBytes(long maxBodyBytes) {
            this.maxBodyBytes = maxBodyBytes;
        }

        /** Maximum number of redirects followed manually (default 5). */
        public int getMaxRedirects() {
            return maxRedirects;
        }

        public void setMaxRedirects(int maxRedirects) {
            this.maxRedirects = maxRedirects;
        }

        public int getMaxItemsPerSource() {
            return maxItemsPerSource;
        }

        public void setMaxItemsPerSource(int maxItemsPerSource) {
            this.maxItemsPerSource = maxItemsPerSource;
        }

        public int getSummaryMaxLength() {
            return summaryMaxLength;
        }

        public void setSummaryMaxLength(int summaryMaxLength) {
            this.summaryMaxLength = summaryMaxLength;
        }

        public Weather getWeather() {
            return weather;
        }

        public void setWeather(Weather weather) {
            this.weather = weather;
        }

        public Rss getRss() {
            return rss;
        }

        public void setRss(Rss rss) {
            this.rss = rss;
        }
    }

    /** Open-Meteo weather + air-quality configuration. */
    public static class Weather {

        private boolean enabled = true;
        private String city = "成都";
        private double latitude = 30.5728;
        private double longitude = 104.0668;
        private String timezone = "Asia/Shanghai";
        private String temperatureUnit = "celsius";
        private String forecastUrl = "https://api.open-meteo.com/v1/forecast";
        private String airQualityUrl = "https://air-quality-api.open-meteo.com/v1/air-quality";
        private String aqiIndex = "us_aqi";

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        public String getCity() {
            return city;
        }

        public void setCity(String city) {
            this.city = city;
        }

        public double getLatitude() {
            return latitude;
        }

        public void setLatitude(double latitude) {
            this.latitude = latitude;
        }

        public double getLongitude() {
            return longitude;
        }

        public void setLongitude(double longitude) {
            this.longitude = longitude;
        }

        public String getTimezone() {
            return timezone;
        }

        public void setTimezone(String timezone) {
            this.timezone = timezone;
        }

        public String getTemperatureUnit() {
            return temperatureUnit;
        }

        public void setTemperatureUnit(String temperatureUnit) {
            this.temperatureUnit = temperatureUnit;
        }

        public String getForecastUrl() {
            return forecastUrl;
        }

        public void setForecastUrl(String forecastUrl) {
            this.forecastUrl = forecastUrl;
        }

        public String getAirQualityUrl() {
            return airQualityUrl;
        }

        public void setAirQualityUrl(String airQualityUrl) {
            this.airQualityUrl = airQualityUrl;
        }

        public String getAqiIndex() {
            return aqiIndex;
        }

        public void setAqiIndex(String aqiIndex) {
            this.aqiIndex = aqiIndex;
        }
    }

    /** RSS/Atom source list configuration. */
    public static class Rss {

        private List<RssSource> sources = new ArrayList<>();

        public List<RssSource> getSources() {
            return sources;
        }

        public void setSources(List<RssSource> sources) {
            this.sources = sources == null ? new ArrayList<>() : sources;
        }
    }

    /** One configured feed: display name + RSS/Atom URL. */
    public static class RssSource {

        private String name;
        private String url;

        public RssSource() {
        }

        public RssSource(String name, String url) {
            this.name = name;
            this.url = url;
        }

        public String getName() {
            return name;
        }

        public void setName(String name) {
            this.name = name;
        }

        public String getUrl() {
            return url;
        }

        public void setUrl(String url) {
            this.url = url;
        }
    }
}
