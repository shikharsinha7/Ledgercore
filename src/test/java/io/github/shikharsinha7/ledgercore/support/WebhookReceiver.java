package io.github.shikharsinha7.ledgercore.support;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * A webhook endpoint for tests: a small HTTP server on 127.0.0.1 that records every request and answers with the
 * status it's told to, after an optional delay, or with a redirect.
 */
public final class WebhookReceiver implements AutoCloseable {

    /** One request as received. Header names are lower-case. */
    public record Received(String path, Map<String, String> headers, String body) {
    }

    public final List<Received> received = Collections.synchronizedList(new ArrayList<>());
    public volatile int status = 200;
    public volatile Duration delay = Duration.ZERO;
    public volatile String redirectTo;

    private final HttpServer server;
    private final ExecutorService handlers = Executors.newCachedThreadPool();

    private WebhookReceiver(HttpServer server) {
        this.server = server;
    }

    public static WebhookReceiver start() {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
            WebhookReceiver receiver = new WebhookReceiver(server);
            server.setExecutor(receiver.handlers);
            server.createContext("/", exchange -> {
                try (InputStream in = exchange.getRequestBody(); OutputStream out = exchange.getResponseBody()) {
                    String body = new String(in.readAllBytes(), StandardCharsets.UTF_8);
                    Map<String, String> headers = new TreeMap<>();
                    exchange.getRequestHeaders().forEach((name, values) -> headers.put(name.toLowerCase(), values.getFirst()));
                    receiver.received.add(new Received(exchange.getRequestURI().getPath(), headers, body));
                    Thread.sleep(receiver.delay.toMillis());
                    if (receiver.redirectTo != null) {
                        exchange.getResponseHeaders().add("Location", receiver.redirectTo);
                        exchange.sendResponseHeaders(302, -1);
                    } else {
                        byte[] answer = "ok".getBytes(StandardCharsets.UTF_8);
                        exchange.sendResponseHeaders(receiver.status, answer.length);
                        out.write(answer);
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } catch (IOException clientWentAway) {
                    // the dispatcher gave up waiting; nothing to answer
                }
            });
            server.start();
            return receiver;
        } catch (IOException e) {
            throw new IllegalStateException("could not start the test receiver", e);
        }
    }

    public String url(String path) {
        return "http://127.0.0.1:" + server.getAddress().getPort() + path;
    }

    public List<Received> at(String path) {
        synchronized (received) {
            return received.stream().filter(r -> r.path().equals(path)).toList();
        }
    }

    @Override
    public void close() {
        server.stop(0);
        handlers.shutdownNow();
    }
}
