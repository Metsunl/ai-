package com.team.briefing.domain;

import com.fasterxml.jackson.annotation.JsonProperty;
import java.math.BigDecimal;

/**
 * Weather block. BigDecimal keeps the numeric representation from the source intact
 * (integer values stay integers in JSON).
 */
public record Weather(
        String city,
        BigDecimal temp,
        BigDecimal high,
        BigDecimal low,
        BigDecimal precip,
        @JsonProperty("updated_at") String updatedAt,
        Integer aqi,
        @JsonProperty("aqi_status") String aqiStatus,
        @JsonProperty("aqi_updated_at") String aqiUpdatedAt) {
}
