package com.mirkamolcode.detection;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.springframework.stereotype.Component;

@Component
public class GmailQuery {
    private final String candidates;
    private final String lookback;

    public GmailQuery(DetectionProperties properties) {
        String senders = Stream.concat(
                        properties.merchants().stream().flatMap(merchant -> merchant.senders().stream()),
                        properties.processors().stream())
                .distinct()
                .collect(Collectors.joining(" OR "));
        this.candidates = "{" + properties.query() + " from:(" + senders + ")}";
        this.lookback = properties.lookback();
    }

    public String buildLookbackQuery() {
        return candidates + " newer_than:" + lookback;
    }

    public Instant calculateLookbackStart(Instant now) {
        int amount = Integer.parseInt(lookback.substring(0, lookback.length() - 1));
        ZonedDateTime utcNow = now.atZone(ZoneOffset.UTC);
        return switch (lookback.charAt(lookback.length() - 1)) {
            case 'd' -> utcNow.minusDays(amount).toInstant();
            case 'y' -> utcNow.minusYears(amount).toInstant();
            default -> utcNow.minusMonths(amount).toInstant();
        };
    }

    public String buildReceivedAfterQuery(Instant instant) {
        return candidates + " after:" + instant.getEpochSecond();
    }
}
