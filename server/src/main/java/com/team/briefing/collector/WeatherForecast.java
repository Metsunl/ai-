package com.team.briefing.collector;

import java.math.BigDecimal;

/** Normalized values from the Open-Meteo forecast endpoint. */
public record WeatherForecast(BigDecimal temp, BigDecimal high, BigDecimal low, BigDecimal precip) {
}
