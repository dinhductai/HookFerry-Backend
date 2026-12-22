package io.github.dinhductai.hookferry.ingestion.config;

import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static io.github.dinhductai.hookferry.ingestion.config.IngestionAnswers.PATH;
import static io.github.dinhductai.hookferry.ingestion.config.IngestionAnswers.TOKEN_PATH;
import static io.github.dinhductai.hookferry.ingestion.config.IngestionAnswers.list;
import static io.github.dinhductai.hookferry.ingestion.config.IngestionAnswers.tokenAnswer;
import static org.assertj.core.api.Assertions.assertThat;

import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import io.github.dinhductai.hookferry.ingestion.TestDatabase;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * With discovery on (M1-11), the Management URL names the service and LoadBalancer spreads the calls across its
 * instances. Spring Cloud's simple discovery client stands in for Eureka with two WireMock "Management" instances.
 */
@SpringBootTest
@Testcontainers
class DiscoveryRoutingIntegrationTest {

    @Container
    static final PostgreSQLContainer POSTGRES = TestDatabase.newContainer();

    @RegisterExtension
    static final WireMockExtension FIRST = management();

    @RegisterExtension
    static final WireMockExtension SECOND = management();

    private static WireMockExtension management() {
        return WireMockExtension.newInstance()
                .options(wireMockConfig().bindAddress("127.0.0.1").dynamicPort())
                .build();
    }

    @DynamicPropertySource
    static void discoveryOn(DynamicPropertyRegistry registry) {
        TestDatabase.registerDataSource(POSTGRES, registry);
        registry.add("hookferry.discovery.enabled", () -> "true");
        registry.add("eureka.client.enabled", () -> "false");
        registry.add("hookferry.management.url", () -> "http://management-service");
        registry.add("spring.cloud.discovery.client.simple.instances.management-service[0].uri", FIRST::baseUrl);
        registry.add("spring.cloud.discovery.client.simple.instances.management-service[1].uri", SECOND::baseUrl);
        // Keycloak's token endpoint is called directly, never through LoadBalancer.
        registry.add("hookferry.service-account.token-uri", () -> FIRST.baseUrl() + TOKEN_PATH);
    }

    @Autowired
    private ManagementConfigClient client;

    @Test
    void spreadsTheCallsAcrossTheInstancesOfTheNamedService() {
        FIRST.stubFor(post(urlEqualTo(TOKEN_PATH)).willReturn(okJson(tokenAnswer(300))));
        FIRST.stubFor(get(urlEqualTo(PATH)).willReturn(okJson(list())));
        SECOND.stubFor(get(urlEqualTo(PATH)).willReturn(okJson(list())));

        for (int call = 0; call < 6; call++) {
            assertThat(client.fetchIngestionEndpoints("test-discovery-" + call)).isNotNull();
        }

        assertThat(FIRST.findAll(getRequestedFor(urlEqualTo(PATH)))).isNotEmpty();
        assertThat(SECOND.findAll(getRequestedFor(urlEqualTo(PATH)))).isNotEmpty();
    }
}
