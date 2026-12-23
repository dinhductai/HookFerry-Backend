package io.github.dinhductai.hookferry.delivery.dispatch;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.sun.net.httpserver.HttpServer;
import io.github.dinhductai.hookferry.delivery.TestDatabase;
import io.github.dinhductai.hookferry.delivery.TestEvents;
import io.github.dinhductai.hookferry.delivery.event.EventRepository;
import io.github.dinhductai.hookferry.delivery.run.DeliveryRunRepository;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** AC-9, concurrency part: the default sixteen workers, real requests, and a destination that counts the ones in progress. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = "hookferry.dispatcher.workers=16")
@Testcontainers
class DispatcherConcurrencyIntegrationTest {

    @Container
    static final PostgreSQLContainer POSTGRES = TestDatabase.newContainer();

    @DynamicPropertySource
    static void dataSource(DynamicPropertyRegistry registry) {
        TestDatabase.registerDataSource(POSTGRES, registry);
    }

    private static final int LIMIT = 5;
    private static final int RUNS = 500;

    private final SingleConnectionDataSource connection = TestDatabase.singleConnection(POSTGRES);
    private final JdbcClient jdbc = JdbcClient.create(connection);
    private final ExecutorService requests = Executors.newVirtualThreadPerTaskExecutor();
    private final AtomicInteger inProgress = new AtomicInteger();
    private final AtomicInteger mostInProgress = new AtomicInteger();
    private HttpServer destination;

    @Autowired
    private Dispatcher dispatcher;

    @Autowired
    private EventRepository events;

    @Autowired
    private DeliveryRunRepository runs;

    @BeforeEach
    void startTheDestination() throws IOException {
        destination = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        destination.setExecutor(requests);
        destination.createContext("/slow", exchange -> {
            mostInProgress.accumulateAndGet(inProgress.incrementAndGet(), Math::max);
            pause(Duration.ofMillis(50));
            // Before the answer: the next request may arrive as soon as Delivery has read it.
            inProgress.decrementAndGet();
            exchange.sendResponseHeaders(204, -1);
            exchange.close();
        });
        destination.createContext("/other", exchange -> {
            exchange.sendResponseHeaders(204, -1);
            exchange.close();
        });
        destination.start();
    }

    @AfterEach
    void stopEverything() {
        dispatcher.stop();
        destination.stop(0);
        requests.shutdownNow();
        connection.destroy();
    }

    @Test
    void neverSendsMoreAtOnceThanTheEndpointsLimitAndServesOthersMeanwhile() {
        TestEvents.replicate(jdbc, TestEvents.ENDPOINT, "ACTIVE", url("/slow"));
        for (int i = 0; i < RUNS; i++) {
            queue(TestEvents.ENDPOINT, "/slow");
        }
        dispatcher.start();
        await().atMost(Duration.ofSeconds(5)).until(() -> mostInProgress.get() == LIMIT);

        UUID other = queue(UUID.randomUUID(), "/other");
        await().atMost(Duration.ofSeconds(2))
                .until(() -> TestRuns.run(jdbc, other).status().equals("SUCCEEDED"));
        assertThat(succeeded()).as("the busy endpoint is not done yet").isLessThan(RUNS);

        await().atMost(Duration.ofSeconds(60)).until(() -> succeeded() == RUNS + 1);
        assertThat(mostInProgress).hasValue(LIMIT);
    }

    private UUID queue(UUID endpointId, String path) {
        return TestRuns.queue(
                events,
                runs,
                TestRuns.event(UUID.randomUUID(), endpointId, "test-correlation_ac9", TestRuns.HEADERS, new byte[] {1}),
                url(path),
                Instant.now());
    }

    private int succeeded() {
        return jdbc.sql("select count(*) from delivery_run where status = 'SUCCEEDED'")
                .query(Integer.class)
                .single();
    }

    private String url(String path) {
        return "http://localhost:" + destination.getAddress().getPort() + path;
    }

    private static void pause(Duration duration) {
        try {
            Thread.sleep(duration);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
