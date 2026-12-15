package io.github.dinhductai.hookferry.delivery.config;

import static io.github.dinhductai.hookferry.delivery.config.DeliveryAnswers.destination;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

import io.github.dinhductai.hookferry.delivery.TestDatabase;
import io.github.dinhductai.hookferry.delivery.config.ConfigReconciler.Outcome;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Where the reconciler's transaction starts, and that two runs never overlap. The Management client is replaced, at
 * the boundary this service owns, so the test can hold a fetch open; everything else is real.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@Testcontainers
class ConfigReconcilerConcurrencyIntegrationTest {

    @Container
    static final PostgreSQLContainer POSTGRES = TestDatabase.newContainer();

    @DynamicPropertySource
    static void dataSource(DynamicPropertyRegistry registry) {
        TestDatabase.registerDataSource(POSTGRES, registry);
    }

    private static final DeliveryEndpointList ONE_ENDPOINT = new DeliveryEndpointList(
            null,
            List.of(new DeliveryEndpointView(
                    "1a000000-0000-4000-8000-000000000001",
                    DeliveryAnswers.PROJECT.toString(),
                    "N",
                    1L,
                    "ACTIVE",
                    destination("a"),
                    null)));

    private final JdbcClient jdbc = TestDatabase.jdbcClient(POSTGRES);

    @MockitoBean
    private ManagementConfigClient management;

    @Autowired
    private ConfigReconciler reconciler;

    @BeforeEach
    void emptyReplica() {
        jdbc.sql("truncate endpoint_replica").update();
    }

    @Test
    void fetchesFromManagementOutsideAnyTransaction() {
        AtomicBoolean transactionDuringFetch = new AtomicBoolean(true);
        when(management.fetchDeliveryEndpoints(anyString())).thenAnswer(call -> {
            transactionDuringFetch.set(TransactionSynchronizationManager.isActualTransactionActive());
            return ONE_ENDPOINT;
        });

        Outcome outcome = reconciler.reconcile();

        assertThat(outcome).isEqualTo(Outcome.SUCCEEDED);
        assertThat(transactionDuringFetch).isFalse();
        assertThat(jdbc.sql("select count(*) from endpoint_replica")
                        .query(Long.class)
                        .single())
                .isOne();
    }

    @Test
    void skipsARunWhileAnotherIsStillRunning() throws Exception {
        CountDownLatch fetchStarted = new CountDownLatch(1);
        CountDownLatch releaseFetch = new CountDownLatch(1);
        when(management.fetchDeliveryEndpoints(anyString())).thenAnswer(call -> {
            fetchStarted.countDown();
            assertThat(releaseFetch.await(10, TimeUnit.SECONDS)).isTrue();
            return ONE_ENDPOINT;
        });
        CompletableFuture<Outcome> first = CompletableFuture.supplyAsync(reconciler::reconcile);
        assertThat(fetchStarted.await(10, TimeUnit.SECONDS)).isTrue();

        Outcome second = reconciler.reconcile();
        releaseFetch.countDown();

        assertThat(second).isEqualTo(Outcome.SKIPPED);
        assertThat(first.get(10, TimeUnit.SECONDS)).isEqualTo(Outcome.SUCCEEDED);
    }
}
