package scamshield.pipeline.analysis;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** One HTTP request; progress is consumed while the agent runs. Retries belong to the agent. */
@Component
@ConditionalOnProperty(name = "scamshield.agent.mode", havingValue = "http")
public class HttpAgentClient implements AgentClient {
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
    private final ObjectMapper json;
    private final URI url;
    private final long timeoutMs;

    public HttpAgentClient(ObjectMapper json,
                           @Value("${scamshield.agent.url}") String url,
                           @Value("${scamshield.agent.timeout-ms}") long timeoutMs,
                           @Value("${scamshield.executor.lease-seconds}") int leaseSeconds) {
        if (timeoutMs <= 0 || leaseSeconds * 1000L <= timeoutMs)
            throw new IllegalStateException("executor lease must exceed the full agent request timeout");
        this.json = json;
        this.url = URI.create(url);
        this.timeoutMs = timeoutMs;
    }

    @Override
    public AnalysisResponse analyze(AnalysisRequest request) throws Exception {
        return analyze(request, event -> {});
    }

    @Override
    public AnalysisResponse analyze(AnalysisRequest request, Consumer<JsonNode> onProgress) throws Exception {
        HttpRequest httpRequest = HttpRequest.newBuilder(url).timeout(Duration.ofMillis(timeoutMs))
                .header("Content-Type", "application/json")
                .header("Accept", "application/x-ndjson, application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(request))).build();
        java.util.concurrent.CompletableFuture<HttpResponse<AnalysisResponse>> pending = http.sendAsync(httpRequest, info -> {
            if (info.statusCode() != 200) {
                return HttpResponse.BodySubscribers.mapping(HttpResponse.BodySubscribers.discarding(), ignored -> {
                    throw new IllegalStateException("Agent HTTP " + info.statusCode());
                });
            }
            if (info.headers().firstValue("Content-Type").orElse("").contains("application/x-ndjson")) {
                return HttpResponse.BodySubscribers.fromLineSubscriber(new Frames(onProgress), Frames::result,
                        StandardCharsets.UTF_8, "\n");
            }
            return HttpResponse.BodySubscribers.mapping(HttpResponse.BodySubscribers.ofString(StandardCharsets.UTF_8),
                    body -> json.readValue(body, AnalysisResponse.class));
        });
        try {
            // Covers headers AND the full streaming body, even when progress keeps arriving.
            return pending.get(timeoutMs, TimeUnit.MILLISECONDS).body();
        } finally {
            if (!pending.isDone()) pending.cancel(true);
        }
    }

    private final class Frames implements Flow.Subscriber<String> {
        private final Consumer<JsonNode> onProgress;
        private AnalysisResponse response;
        private Frames(Consumer<JsonNode> onProgress) { this.onProgress = onProgress; }
        @Override public void onSubscribe(Flow.Subscription subscription) { subscription.request(Long.MAX_VALUE); }
        @Override public void onNext(String line) {
            if (line.isBlank()) return;
            JsonNode frame = json.readTree(line);
            if (response != null) throw new IllegalStateException("Frame after agent result");
            switch (frame.path("type").asString()) {
                case "progress" -> onProgress.accept(frame.path("data"));
                case "result" -> response = json.treeToValue(frame.path("data"), AnalysisResponse.class);
                case "error" -> throw new IllegalStateException("Agent stream failed");
                default -> throw new IllegalStateException("Unknown agent frame");
            }
        }
        @Override public void onError(Throwable error) { }
        @Override public void onComplete() { }
        private AnalysisResponse result() {
            if (response == null) throw new IllegalStateException("Agent stream ended without a result");
            return response;
        }
    }
}
