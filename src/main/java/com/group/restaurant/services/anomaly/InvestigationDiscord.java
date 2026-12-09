package com.group.restaurant.services.anomaly;

import static com.group.restaurant.services.anomaly.Investigation.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.group.restaurant.enums.AnomalySeverity;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
@Slf4j
class InvestigationDiscord {
    private final ObjectMapper json;
    private final String webhook;
    private final String reportUrl;
    private final HttpClient http =
            HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();

    InvestigationDiscord(
            ObjectMapper json,
            @Value("${DISCORD_ANOMALY_WEBHOOK_URL:}") String webhook,
            @Value("${anomaly.agent.report-url:https://ttpos-restaurant.thanhtrung.click}")
                    String reportUrl) {
        this.json = json;
        this.webhook = webhook.strip();
        this.reportUrl = reportUrl;
    }

    void send(Job job, Outcome result) {
        if (!webhook.matches("https://discord(?:app)?\\.com/api/webhooks/[0-9]+/[A-Za-z0-9_-]+")
                || job.severity() != AnomalySeverity.CRITICAL
                || (result.verdict() != Verdict.SUSPICIOUS
                        && result.verdict() != Verdict.LIKELY_FRAUD)) return;
        String content =
                "Điều tra vận hành #"
                        + job.id()
                        + " · Chi nhánh #"
                        + job.branchId()
                        + " · "
                        + job.type().getDescription()
                        + " · "
                        + result.verdict().name()
                        + "\n"
                        + result.summary();
        if (reportUrl.matches("https://[A-Za-z0-9./_-]+")) content += "\n" + reportUrl;
        try {
            var request =
                    HttpRequest.newBuilder(URI.create(webhook))
                            .timeout(Duration.ofSeconds(4))
                            .header("Content-Type", "application/json")
                            .POST(
                                    HttpRequest.BodyPublishers.ofString(
                                            json.writeValueAsString(
                                                    Map.of(
                                                            "content",
                                                            content,
                                                            "allowed_mentions",
                                                            Map.of("parse", List.of())))))
                            .build();
            int status = http.send(request, HttpResponse.BodyHandlers.discarding()).statusCode();
            if (status / 100 != 2)
                log.warn("Investigation Discord HTTP {} id={}", status, job.id());
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        } catch (Exception ex) {
            log.warn(
                    "Investigation Discord unavailable id={} cause={}",
                    job.id(),
                    ex.getClass().getSimpleName());
        }
    }
}
