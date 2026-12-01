package com.ewallet.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * Redis của rate limit treo hoặc chết: gateway cho request qua trong thời gian giới hạn (fail-open), không treo tới
 * timeout mặc định 60 giây của Lettuce. Redis riêng cho test này vì test dừng nó.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
class GatewayRedisDownTest {

    static final AtomicInteger RECEIVED = new AtomicInteger();
    static final HttpServer IDENTITY;

    static {
        try {
            IDENTITY = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            IDENTITY.createContext("/", exchange -> {
                RECEIVED.incrementAndGet();
                exchange.getRequestBody().readAllBytes();
                byte[] bytes = "{}".getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
                exchange.close();
            });
            IDENTITY.start();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @Container
    static final GenericContainer<?> REDIS = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("ewallet.gateway.identity-uri", () -> "http://127.0.0.1:" + IDENTITY.getAddress().getPort());
        registry.add("spring.data.redis.host", REDIS::getHost);
        registry.add("spring.data.redis.port", () -> REDIS.getMappedPort(6379));
    }

    @AfterAll
    static void stopIdentity() {
        IDENTITY.stop(0);
    }

    @LocalServerPort int port;
    final HttpClient http = HttpClient.newHttpClient();

    @Test
    @DisplayName("Redis treo (pause) rồi chết (stop): request vẫn tới identity trong vòng 3 giây")
    void failsOpenQuicklyWhenRedisIsUnavailable() throws Exception {
        assertThat(timedLogin()).isEqualTo(200); // kết nối tới Redis đã được mở trước khi Redis gặp sự cố

        var docker = REDIS.getDockerClient();
        docker.pauseContainerCmd(REDIS.getContainerId()).exec();
        try {
            assertThat(timedLogin()).isEqualTo(200);
        } finally {
            docker.unpauseContainerCmd(REDIS.getContainerId()).exec();
        }

        REDIS.stop();
        assertThat(timedLogin()).isEqualTo(200);
        assertThat(timedLogin()).isEqualTo(200);
        assertThat(RECEIVED.get()).isEqualTo(4);
    }

    /** Gửi một request công khai; hỏng nếu quá 3 giây. */
    int timedLogin() throws Exception {
        long start = System.nanoTime();
        HttpResponse<String> response = http.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port
                        + "/api/v1/auth/login")).timeout(Duration.ofSeconds(10))
                .header("Content-Type", "application/json").header("X-Forwarded-For", "198.51.100.77")
                .POST(HttpRequest.BodyPublishers.ofString("{}")).build(), HttpResponse.BodyHandlers.ofString());
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(3));
        return response.statusCode();
    }
}
