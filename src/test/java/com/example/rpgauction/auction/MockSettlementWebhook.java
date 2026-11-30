package com.example.rpgauction.auction;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntFunction;
import java.util.regex.Pattern;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

/** 로컬 루프백에서만 요청을 받고 응답 코드·대기를 제어한다. */
final class MockSettlementWebhook implements AutoCloseable {

    private final HttpServer server;
    private final java.util.concurrent.ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
    private final AtomicInteger count = new AtomicInteger();
    private final LinkedBlockingQueue<Request> requests = new LinkedBlockingQueue<>();

    MockSettlementWebhook(IntFunction<Reply> replies) throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(executor);
        server.createContext("/api/webhooks/local/probe-token", exchange -> handle(exchange, replies));
        server.start();
    }

    URI uri() {
        return URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/api/webhooks/local/probe-token?wait=false");
    }

    Request next() throws InterruptedException {
        Request request = requests.poll(8, TimeUnit.SECONDS);
        if (request == null) {
            throw new AssertionError("No webhook request arrived");
        }
        return request;
    }

    Request unexpected() throws InterruptedException {
        return requests.poll(250, TimeUnit.MILLISECONDS);
    }

    private void handle(HttpExchange exchange, IntFunction<Reply> replies) throws IOException {
        try (exchange) {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            Reply reply = replies.apply(count.incrementAndGet());
            requests.add(new Request(exchange.getRequestMethod(), exchange.getRequestURI().getQuery(), body, System.nanoTime()));
            if (reply.gate() != null) {
                reply.gate().await(10, TimeUnit.SECONDS);
            }
            if (reply.status() == 0) {
                // 본문을 받은 수신기가 HTTP 응답을 보내기 전에 연결을 닫는다.
                return;
            }
            if (reply.retryAfter() != null) {
                exchange.getResponseHeaders().add("Retry-After", reply.retryAfter());
            }
            byte[] confirmation = "{}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(reply.status(), confirmation.length);
            exchange.getResponseBody().write(confirmation);
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
        }
    }

    @Override
    public void close() {
        server.stop(0);
        executor.shutdownNow();
    }

    record Reply(int status, String retryAfter, CountDownLatch gate) {
        Reply(int status) {
            this(status, null, null);
        }

        static Reply disconnect() {
            return new Reply(0);
        }
    }

    record Request(String method, String query, String body, long receivedAt) {
        String alertId() {
            var match = Pattern.compile("알림 ID ([a-f0-9-]{36})").matcher(body);
            if (!match.find()) {
                throw new AssertionError("Webhook payload has no alert id");
            }
            return match.group(1);
        }
    }
}
