package io.github.dinhductai.hookferry.ingestion.config;

import io.github.dinhductai.hookferry.ingestion.correlation.CorrelationIdFilter;
import io.github.dinhductai.hookferry.ingestion.discovery.DiscoveryRouting;
import java.net.http.HttpClient;
import java.util.List;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.http.converter.json.JacksonJsonHttpMessageConverter;
import org.springframework.security.oauth2.core.OAuth2AuthorizationException;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.MapperFeature;
import tools.jackson.databind.cfg.CoercionAction;
import tools.jackson.databind.cfg.CoercionInputShape;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.type.LogicalType;

/**
 * Reads Ingestion's view of every endpoint from Management's internal configuration API. Only
 * {@link ConfigReconciler} calls it, never a request path, so a webhook never waits on Management.
 *
 * <p>Every call has a connect and a read timeout, never follows a redirect, and sends the service account's token
 * ({@link ServiceAccountTokens}) only in the {@code Authorization} header. Only a 200 answer is read, and only as
 * strictly typed JSON.
 */
@Component
public class ManagementConfigClient implements DisposableBean {

    static final String INGESTION_ENDPOINTS_PATH = "/internal/v1/ingestion/endpoints";

    /**
     * Reads the answer exactly as the contract types it: no number from a string or a fraction ({@code "8"} or
     * {@code 8.9} as a configVersion), no string from a number (a 64-digit number as a hash), and no repeated key, of
     * which Jackson would otherwise keep the last. For this client only; unknown fields are still ignored, by the
     * response records.
     */
    private static final JsonMapper STRICT_JSON = JsonMapper.builder()
            .disable(MapperFeature.ALLOW_COERCION_OF_SCALARS)
            .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            // ALLOW_COERCION_OF_SCALARS does not cover number to string: Jackson keeps that unless told to fail.
            .withCoercionConfig(
                    LogicalType.Textual,
                    textual -> textual.setCoercion(CoercionInputShape.Integer, CoercionAction.Fail)
                            .setCoercion(CoercionInputShape.Float, CoercionAction.Fail)
                            .setCoercion(CoercionInputShape.Boolean, CoercionAction.Fail))
            .build();

    private final HttpClient httpClient;
    private final RestClient restClient;

    /**
     * @throws IllegalStateException if the service account's secret is malformed; the message names the variable,
     *     never the value
     */
    public ManagementConfigClient(
            ManagementClientProperties properties, ServiceAccountProperties serviceAccount, DiscoveryRouting routing) {
        this.httpClient = HttpClient.newBuilder()
                // HTTP/1.1 only: the JDK would otherwise offer Management an h2c upgrade on every plain-HTTP call.
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(properties.connectTimeout())
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
        JdkClientHttpRequestFactory requestFactory = new JdkClientHttpRequestFactory(httpClient);
        requestFactory.setReadTimeout(properties.readTimeout());
        // With discovery on, the URL names Management and LoadBalancer picks an instance per call (M1-11).
        this.restClient = routing.apply(RestClient.builder())
                .requestFactory(requestFactory)
                .baseUrl(properties.url())
                .configureMessageConverters(
                        converters -> converters.withJsonConverter(new JacksonJsonHttpMessageConverter(STRICT_JSON)))
                .requestInterceptor(ServiceAccountTokens.interceptor(serviceAccount, requestFactory))
                .defaultHeaders(headers -> headers.setAccept(List.of(MediaType.APPLICATION_JSON)))
                .build();
    }

    /**
     * Fetches every endpoint, disabled and deleted ones included. Call it outside any transaction.
     *
     * @param correlationId sent as {@value CorrelationIdFilter#HEADER}, so Management's log lines for the call carry it
     * @return the answer as read, unchecked; {@code null} if it had no body
     * @throws UnexpectedStatusException if Management answers with a status other than 200 that is not an error
     * @throws RestClientException if Management cannot be reached, answers with an error status or sends something
     *     that is not strictly typed JSON. Its message can quote the URL and the response body, so never log it.
     * @throws OAuth2AuthorizationException if Keycloak gives no token: unreachable, or it refused the credentials.
     *     Management is then not called.
     */
    public @Nullable IngestionEndpointList fetchIngestionEndpoints(String correlationId) {
        return restClient
                .get()
                .uri(INGESTION_ENDPOINTS_PATH)
                .header(CorrelationIdFilter.HEADER, correlationId)
                .retrieve()
                // Before Spring's default handler, which raises only on 4xx and 5xx: a redirect or a 206 is not read.
                .onStatus(ManagementConfigClient::isUnexpectedSuccess, (request, response) -> {
                    throw new UnexpectedStatusException(response.getStatusCode().value());
                })
                .body(IngestionEndpointList.class);
    }

    /**
     * Fetches one endpoint, whatever its status. Call it outside any transaction. The same failures as
     * {@link #fetchIngestionEndpoints}; Management answers 404 with an {@link HttpClientErrorException.NotFound} when
     * no endpoint has this ID.
     *
     * @return the answer as read, unchecked; {@code null} if it had no body
     */
    public @Nullable IngestionEndpointView fetchIngestionEndpoint(UUID endpointId, String correlationId) {
        return restClient
                .get()
                .uri(INGESTION_ENDPOINTS_PATH + "/{endpointId}", endpointId)
                .header(CorrelationIdFilter.HEADER, correlationId)
                .retrieve()
                .onStatus(ManagementConfigClient::isUnexpectedSuccess, (request, response) -> {
                    throw new UnexpectedStatusException(response.getStatusCode().value());
                })
                .body(IngestionEndpointView.class);
    }

    private static boolean isUnexpectedSuccess(HttpStatusCode status) {
        return status.value() != HttpStatus.OK.value() && !status.isError();
    }

    /** Aborts a call still in flight, so shutdown does not wait for Management. */
    @Override
    public void destroy() {
        httpClient.shutdownNow();
    }
}
