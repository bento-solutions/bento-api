package com.bento.crm.assistant.voice;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.time.DayOfWeek;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;

/**
 * {@code app.ai.voice}: the model behind the voice assistant. Any provider that speaks the
 * OpenAI chat-completions format works (DeepSeek by default); with no API key the voice
 * assistant stays off and the voice bar keeps its built-in commands only.
 *
 * <p>Prices are per million tokens, in US dollars, at the provider's list (peak) rate; they are
 * only used to count the cost of each request against an organization's monthly budget.
 */
@Data
@Component
@ConfigurationProperties(prefix = "app.ai.voice")
public class VoiceAssistantProperties {

    private String baseUrl = "https://api.deepseek.com";
    private String apiKey;
    private String model = "deepseek-v4-pro";
    /** none, low, high or max: how much the model thinks before answering (more thinking, more output tokens). */
    private String reasoningEffort = "low";
    private int maxTokens = 8000;
    private int timeoutSeconds = 120;
    /** Model calls allowed for one request (each tool or screen round is one call; filling a form takes a few). */
    private int maxSteps = 30;
    /** How long one request may run in all, across its steps (a long task reads, fills and writes many things). */
    private int requestMinutes = 20;
    /** A conversation idle for longer is forgotten. They are kept in the database, so a restart does not lose them. */
    private int conversationMinutes = 480;
    /**
     * A conversation longer than this (in characters, about four per token) drops its oldest
     * exchanges, so a long working session neither overflows the model nor costs more at each step.
     */
    private int maxHistoryChars = 500_000;
    /** Changes one request may queue for a single confirmation. */
    private int maxQueuedCalls = 30;
    /** Budget given to an organization until an admin sets its own. */
    private BigDecimal defaultMonthlyBudgetUsd = new BigDecimal("30");

    private BigDecimal priceInputMiss = new BigDecimal("1.32");
    private BigDecimal priceInputHit = new BigDecimal("0.044");
    private BigDecimal priceOutput = new BigDecimal("3.96");
    /**
     * Multiplier outside the provider's peak hours (DeepSeek: half price). 1 for providers
     * with one price at all hours.
     */
    private BigDecimal offPeakFactor = new BigDecimal("0.5");
    /** Peak hours, UTC, Monday to Friday, as "from-to" hour ranges (DeepSeek: 01-04 and 06-10). */
    private String peakHoursUtc = "01-04,06-10";

    public boolean isConfigured() {
        return apiKey != null && !apiKey.isBlank();
    }

    /** Whether list (peak) prices apply at this moment. */
    public boolean isPeak(ZonedDateTime when) {
        ZonedDateTime utc = when.withZoneSameInstant(ZoneOffset.UTC);
        if (utc.getDayOfWeek() == DayOfWeek.SATURDAY || utc.getDayOfWeek() == DayOfWeek.SUNDAY) {
            return false;
        }
        int hour = utc.getHour();
        for (String range : peakHoursUtc.split(",")) {
            String[] fromTo = range.trim().split("-");
            if (fromTo.length == 2 && hour >= Integer.parseInt(fromTo[0].trim()) && hour < Integer.parseInt(fromTo[1].trim())) {
                return true;
            }
        }
        return false;
    }
}
