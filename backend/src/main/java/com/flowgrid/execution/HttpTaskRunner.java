package com.flowgrid.execution;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;

import com.flowgrid.definition.HttpCall;
import jakarta.annotation.PreDestroy;
import org.apache.hc.client5.http.DnsResolver;
import org.apache.hc.client5.http.SystemDefaultDnsResolver;
import org.apache.hc.client5.http.classic.methods.HttpUriRequestBase;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder;
import org.apache.hc.core5.http.ContentType;
import org.apache.hc.core5.http.io.entity.StringEntity;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** Sends one HTTP request per attempt. The engine interrupts the calling thread when the task times out. */
@Component
class HttpTaskRunner implements AutoCloseable {
    private final CloseableHttpClient publicOnly;
    private final CloseableHttpClient trusted;
    private final Set<String> allowed;

    /** Allowed hosts are exact host:port pairs chosen by the operator. They may be internal. */
    @Autowired
    HttpTaskRunner(@Value("${flowgrid.http.allowed-hosts}") List<String> allowedHosts) {
        this(allowedHosts, new PublicAddresses());
    }

    HttpTaskRunner(List<String> allowedHosts, DnsResolver resolver) {
        allowed = allowedHosts.stream().map(host -> host.strip().toLowerCase(Locale.ROOT))
                .filter(host -> !host.isEmpty()).collect(Collectors.toUnmodifiableSet());
        for (var host : allowed) {
            if (!host.matches(".+:\\d{1,5}")) throw new IllegalArgumentException("allowed-hosts entries must be host:port");
        }
        publicOnly = client(resolver);
        trusted = client(SystemDefaultDnsResolver.INSTANCE);
    }

    private static CloseableHttpClient client(DnsResolver resolver) {
        // Worker count limits concurrency. These limits only keep the small library defaults from adding a queue.
        var connections = PoolingHttpClientConnectionManagerBuilder.create().setDnsResolver(resolver)
                .setMaxConnTotal(1000).setMaxConnPerRoute(1000).build();
        // Redirects could lead to an internal address or repeat a write, and retries belong to the engine.
        return HttpClients.custom().setConnectionManager(connections).setUserAgent("FlowGrid")
                .disableRedirectHandling().disableAutomaticRetries().disableCookieManagement()
                .disableAuthCaching().disableContentCompression().build();
    }

    void run(TaskContext context, HttpCall call) throws TaskFailedException {
        var uri = URI.create(call.url());
        var request = new HttpUriRequestBase(call.method(), uri);
        // Task IDs allow any character, so encode them for use in a header.
        request.setHeader("Idempotency-Key", context.executionId() + ":"
                + URLEncoder.encode(context.taskId(), StandardCharsets.UTF_8));
        if (call.body() != null) request.setEntity(new StringEntity(call.body().toString(), ContentType.APPLICATION_JSON));
        int status;
        // Closing without reading drops the connection, so a huge response costs nothing.
        try (var response = (allowed.contains(authority(uri)) ? trusted : publicOnly).executeOpen(null, request, null)) {
            status = response.getCode();
        } catch (PublicAddresses.BlockedException blocked) {
            throw new TaskFailedException("Address not allowed", false);
        } catch (IOException error) {
            // The server may have acted before the connection broke. The idempotency key covers that.
            throw new TaskFailedException("HTTP request failed", true);
        }
        if (status >= 200 && status < 300) return;
        boolean retryable = status >= 500 || status == 408 || status == 425 || status == 429;
        throw new TaskFailedException("HTTP " + status, retryable);
    }

    private static String authority(URI uri) {
        int port = uri.getPort() != -1 ? uri.getPort() : "https".equalsIgnoreCase(uri.getScheme()) ? 443 : 80;
        return uri.getHost().toLowerCase(Locale.ROOT) + ":" + port;
    }

    @Override
    @PreDestroy
    public void close() throws IOException {
        publicOnly.close();
        trusted.close();
    }
}
