package scamshield.pipeline.analysis;

import static org.junit.jupiter.api.Assertions.*;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

class HttpAgentClientTest {
    final ObjectMapper json = new ObjectMapper();
    final HttpServer server;
    final AtomicInteger requests = new AtomicInteger();
    HttpAgentClientTest() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
    }
    @AfterEach void stop() { server.stop(0); }
    HttpAgentClient client(long timeout) {
        return new HttpAgentClient(json, "http://127.0.0.1:" + server.getAddress().getPort() + "/analyze", timeout, 10);
    }
    AnalysisRequest request() {
        return new AnalysisRequest("call", 3, 1, 7, 7,
                List.of(new AnalysisRequest.Turn(1, "SPEECH", "p1", "context", null)),
                List.of(new AnalysisRequest.Turn(7, "SPEECH", "p2", "new", null)), null, 0);
    }
    String contract(String name) throws IOException {
        return Files.readString(Path.of("..", "agent-bridge", "contract", name));
    }

    @Test
    void streamsProgressBeforeResultAndPreservesNullFailureContract() throws Exception {
        var finish = new CountDownLatch(1);
        var progress = new CountDownLatch(1);
        String result = json.writeValueAsString(json.readTree(contract("response_failed.json")));
        server.createContext("/analyze", exchange -> {
            requests.incrementAndGet();
            assertTrue(exchange.getRequestHeaders().getFirst("Accept").contains("application/x-ndjson"));
            var sent = json.readTree(exchange.getRequestBody().readAllBytes());
            assertEquals(1, sent.path("context").get(0).path("seq").asLong());
            assertEquals(7, sent.path("turns").get(0).path("seq").asLong());
            exchange.getResponseHeaders().add("Content-Type", "application/x-ndjson; charset=utf-8");
            exchange.sendResponseHeaders(200, 0);
            try (var body = exchange.getResponseBody()) {
                body.write("{\"type\":\"progress\",\"data\":{\"status\":\"analyzing\",\"seqs\":[7]}}\n".getBytes(StandardCharsets.UTF_8));
                body.flush();
                try { assertTrue(finish.await(5, TimeUnit.SECONDS)); }
                catch (InterruptedException e) { throw new IOException(e); }
                body.write(("{\"type\":\"result\",\"data\":" + result + "}\n").getBytes(StandardCharsets.UTF_8));
            }
        });
        server.start();
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var response = executor.submit(() -> client(5000).analyze(request(), e -> progress.countDown()));
            try {
                assertTrue(progress.await(3, TimeUnit.SECONDS));
                assertFalse(response.isDone());
            } finally { finish.countDown(); }
            var resultResponse = response.get(5, TimeUnit.SECONDS);
            assertNull(resultResponse.score());
            assertNull(resultResponse.status());
            assertEquals("failed", resultResponse.analysisStatus());
            assertEquals(4, resultResponse.failures().getFirst().attempts());
            assertEquals(1, requests.get());
        }
    }

    @Test
    void fullBodyDeadlineStillExpiresWhileProgressArrives() {
        server.createContext("/analyze", exchange -> {
            requests.incrementAndGet();
            exchange.getRequestBody().readAllBytes();
            exchange.getResponseHeaders().add("Content-Type", "application/x-ndjson");
            exchange.sendResponseHeaders(200, 0);
            try (var body = exchange.getResponseBody()) {
                for (int i = 0; i < 50; i++) {
                    body.write("{\"type\":\"progress\",\"data\":{\"status\":\"analyzing\"}}\n".getBytes(StandardCharsets.UTF_8));
                    body.flush();
                    try { Thread.sleep(50); } catch (InterruptedException e) { return; }
                }
            } catch (IOException disconnected) { }
        });
        server.start();
        assertThrows(TimeoutException.class, () -> client(300).analyze(request()));
        assertEquals(1, requests.get());
    }

    @Test
    void httpFailureIsNotRetried() {
        server.createContext("/analyze", exchange -> {
            requests.incrementAndGet();
            exchange.getRequestBody().readAllBytes();
            exchange.sendResponseHeaders(503, -1);
            exchange.close();
        });
        server.start();
        assertThrows(Exception.class, () -> client(3000).analyze(request()));
        assertEquals(1, requests.get());
    }

    @Test
    void jsonCompatibilityAndPerFindingContextAreRetained() throws Exception {
        String result = contract("response_partial_failure.json");
        server.createContext("/analyze", exchange -> {
            exchange.getRequestBody().readAllBytes();
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            byte[] bytes = result.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, bytes.length);
            try (var body = exchange.getResponseBody()) { body.write(bytes); }
        });
        server.start();
        var response = client(3000).analyze(request());
        assertEquals(40, response.score());
        assertEquals(List.of(2L), response.contextSeqs());
        assertEquals(List.of(2L), response.findings().getFirst().contextSeqs());
    }

    @Test
    void sendsChatWithServerSequenceAndReadsUrlOnlyResultWithoutInventingCallScore() throws Exception {
        String result = contract("response_url_chat.json");
        server.createContext("/analyze", exchange -> {
            var sent = json.readTree(exchange.getRequestBody().readAllBytes());
            assertEquals("p2:m1", sent.path("chat").get(0).path("id").asString());
            assertEquals(1, sent.path("chat").get(0).path("seq").asLong());
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            byte[] bytes = result.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, bytes.length);
            try (var body = exchange.getResponseBody()) { body.write(bytes); }
        });
        server.start();
        var req = new AnalysisRequest("call", 3, 1, 1, 1, List.of(),
                List.of(new AnalysisRequest.Turn(1, "CHAT", "p2", "https://example.com", null, "m1")), null, 0);
        var response = client(5000).analyze(req);
        assertTrue(response.completed());
        assertFalse(response.callAnalyzed());
        assertNull(response.score());
        assertNull(response.action());
        assertEquals("m1", response.urlAnalyses().getFirst().messageId());
        assertEquals("unknown", response.urlAnalyses().getFirst().judgment());
        assertTrue(response.urlAnalyses().getFirst().tool().path("is_mock").asBoolean());
    }

    @Test
    void readsNumberLookupResultsWithRaisedCallScore() throws Exception {
        String result = contract("response_lookup_chat.json");
        server.createContext("/analyze", exchange -> {
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            byte[] bytes = result.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, bytes.length);
            try (var body = exchange.getResponseBody()) { body.write(bytes); }
        });
        server.start();
        var req = new AnalysisRequest("call", 3, 1, 1, 1, List.of(),
                List.of(new AnalysisRequest.Turn(1, "CHAT", "p2", "111-222-3333-4444 010-0000-1111", null, "m1")), null, 0);
        var response = client(5000).analyze(req);
        assertTrue(response.completed());
        // 위험 계좌(F1)·전화번호(F3)는 에이전트가 통화 상태에 넣어 점수로 온다.
        assertTrue(response.callAnalyzed());
        assertEquals(80, response.score());
        assertEquals(AnalysisResponse.WARN, response.action());
        assertEquals(List.of("account", "phone"), response.lookupAnalyses().stream().map(l -> l.type()).toList());
        var account = response.lookupAnalyses().getFirst();
        assertEquals("m1", account.messageId());
        assertEquals("11122233334444", account.value());
        assertEquals("risky", account.judgment());
        assertTrue(account.tool().path("is_mock").asBoolean());
    }
}
