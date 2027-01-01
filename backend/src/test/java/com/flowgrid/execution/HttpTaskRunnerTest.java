package com.flowgrid.execution;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.flowgrid.definition.HttpCall;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.*;

@Timeout(15)
class HttpTaskRunnerTest {
    private record Received(String method, String path, String key, String type, String body) {}

    private final List<Received> received = new CopyOnWriteArrayList<>();
    private final TaskContext context = new TaskContext(UUID.randomUUID(), "pay\r\nX-Evil: ü", 1);
    private HttpServer server;
    private int port;

    @BeforeEach
    void serve() throws IOException {
        // All interfaces, so an address that slipped through the check would really reach it.
        server = HttpServer.create(new InetSocketAddress(0), 0);
        server.createContext("/", exchange -> {
            var headers = exchange.getRequestHeaders();
            received.add(new Received(exchange.getRequestMethod(), exchange.getRequestURI().toString(),
                    headers.getFirst("Idempotency-Key"), headers.getFirst("Content-Type"),
                    new String(exchange.getRequestBody().readAllBytes())));
            exchange.getResponseHeaders().add("Location", "/elsewhere");
            exchange.sendResponseHeaders(Integer.parseInt(exchange.getRequestURI().getPath().substring(1)), -1);
            exchange.close();
        });
        server.start();
        port = server.getAddress().getPort();
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    private void call(HttpTaskRunner runner, String method, String url, Object body) throws TaskFailedException {
        runner.run(context, new HttpCall(method, url, body == null ? null : new ObjectMapper().valueToTree(body)));
    }

    @Test
    void sendsTheRequestWithASafeStableIdempotencyKey() throws Exception {
        try (var runner = new HttpTaskRunner(List.of("127.0.0.1:" + port))) {
            call(runner, "POST", "http://127.0.0.1:" + port + "/201?a=b", Map.of("amount", 1000));
            call(runner, "GET", "http://127.0.0.1:" + port + "/200", null);
        }
        String key = context.executionId() + ":pay%0D%0AX-Evil%3A+%C3%BC";
        assertThat(received.getFirst().type()).startsWith("application/json");
        assertThat(received).extracting(Received::method, Received::path, Received::key, Received::body).containsExactly(
                tuple("POST", "/201?a=b", key, "{\"amount\":1000}"), tuple("GET", "/200", key, ""));
    }

    @Test
    void onlyTemporaryStatusesAreRetryableAndRedirectsAreNotFollowed() throws Exception {
        try (var runner = new HttpTaskRunner(List.of("127.0.0.1:" + port))) {
            for (int status : new int[] {302, 307, 400, 401, 404, 408, 425, 429, 500, 503}) {
                var error = catchThrowableOfType(TaskFailedException.class,
                        () -> call(runner, "POST", "http://127.0.0.1:" + port + "/" + status, Map.of()));
                assertThat(error).hasMessage("HTTP " + status);
                assertThat(error.retryable()).isEqualTo(status == 408 || status == 425 || status == 429 || status >= 500);
            }
        }
        assertThat(received).hasSize(10).noneMatch(r -> r.path().contains("elsewhere"));
    }

    @Test
    void connectionFailureIsRetryable() throws Exception {
        server.stop(0);
        try (var runner = new HttpTaskRunner(List.of("127.0.0.1:" + port))) {
            var error = catchThrowableOfType(TaskFailedException.class,
                    () -> call(runner, "GET", "http://127.0.0.1:" + port + "/200", null));
            assertThat(error).hasMessage("HTTP request failed");
            assertThat(error.retryable()).isTrue();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"127.0.0.1", "localhost", "LOCALHOST", "2130706433", "0.0.0.0",
            "[::1]", "[::]", "[::ffff:127.0.0.1]", "[0:0:0:0:0:ffff:7f00:1]"})
    void internalSpellingsNeverReachTheServer(String host) throws Exception {
        // Another port on an allowed host stays blocked too.
        try (var runner = new HttpTaskRunner(List.of("127.0.0.1:1", "localhost:1"))) {
            var error = catchThrowableOfType(TaskFailedException.class,
                    () -> call(runner, "GET", "http://" + host + ":" + port + "/200", null));
            assertThat(error).hasMessage("Address not allowed");
            assertThat(error.retryable()).isFalse();
        }
        assertThat(received).isEmpty();
    }

    @Test
    void nameIsResolvedOnceAndAnyInternalAnswerBlocksIt() throws Exception {
        var loopback = InetAddress.getByName("127.0.0.1");
        var outside = InetAddress.getByName("93.184.215.14");
        var lookups = new CopyOnWriteArrayList<String>();
        try (var runner = new HttpTaskRunner(List.of(), new PublicAddresses() {
            @Override InetAddress[] lookup(String host) {
                lookups.add(host);
                return new InetAddress[] {outside, loopback};
            }
        })) {
            assertThatThrownBy(() -> call(runner, "GET", "http://mixed.example:" + port + "/200", null))
                    .hasMessage("Address not allowed");
        }
        assertThat(lookups).containsExactly("mixed.example");
        assertThat(received).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"0.1.2.3", "10.0.0.1", "100.64.0.1", "100.100.100.200", "127.9.9.9", "169.254.169.254",
            "172.16.0.1", "172.31.255.255", "192.0.0.1", "192.0.2.1", "192.88.99.1", "192.168.1.1", "198.18.0.1",
            "198.51.100.1", "203.0.113.1", "168.63.129.16", "224.0.0.1", "255.255.255.255",
            "::", "::1", "::127.0.0.1", "::ffff:10.0.0.1", "64:ff9b::a9fe:a9fe", "100::1", "fc00::1", "fd00:ec2::254",
            "fe80::1", "fec0::1", "ff02::1", "2001::1", "2001:db8::1", "2002:7f00:1::", "3fff::1"})
    void internalAndReservedAddressesAreNotPublic(String address) throws Exception {
        assertThat(PublicAddresses.isPublic(InetAddress.getByName(address))).isFalse();
    }

    @ParameterizedTest
    @ValueSource(strings = {"1.1.1.1", "8.8.8.8", "100.63.0.1", "100.128.0.1", "172.15.0.1", "172.32.0.1",
            "192.0.1.1", "198.20.0.1", "223.255.255.255", "2606:4700:4700::1111", "2001:4860:4860::8888"})
    void ordinaryAddressesArePublic(String address) throws Exception {
        assertThat(PublicAddresses.isPublic(InetAddress.getByName(address))).isTrue();
    }
}
