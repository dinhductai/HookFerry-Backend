package io.github.dinhductai.hookferry.ingestion.config;

import io.github.dinhductai.hookferry.ingestion.correlation.CorrelationIdFilter;
import java.net.http.HttpClient;
import java.util.List;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

/**
 * Reads Ingestion's view of every endpoint from Management's internal configuration API. Only
 * {@link ConfigReconciler} calls it, never a request path, so a webhook never waits on Management.
 *
 * <p>Every call has a connect and a read timeout, never follows a redirect, and sends the internal token only in the
 * {@code Authorization} header.
 */
@Component
public class ManagementConfigClient implements DisposableBean {

    static final String INGESTION_ENDPOINTS_PATH = "/internal/v1/ingestion/endpoints";

    /** The same rule Management applies: at least 43 characters, the shortest encoding of 32 random bytes. */
    private static final Pattern VALID_TOKEN = Pattern.compile("[A-Za-z0-9._~+/-]{43,}=*");

    private final HttpClient httpClient;
    private final RestClient restClient;

    /**
     * @throws IllegalStateException if the internal token is malformed; the message names the variable, never the
     *     value
     */
    public ManagementConfigClient(ManagementClientProperties properties, InternalApiProperties internalApi) {
        String token = requireValidToken(internalApi.token());
        this.httpClient = HttpClient.newBuilder()
                // HTTP/1.1 only: the JDK would otherwise offer Management an h2c upgrade on every plain-HTTP call.
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(properties.connectTimeout())
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
        JdkClientHttpRequestFactory requestFactory = new JdkClientHttpRequestFactory(httpClient);
        requestFactory.setReadTimeout(properties.readTimeout());
        this.restClient = RestClient.builder()
                .requestFactory(requestFactory)
                .baseUrl(properties.url())
                .defaultHeaders(headers -> {
                    headers.setBearerAuth(token);
                    headers.setAccept(List.of(MediaType.APPLICATION_JSON));
                })
                .build();
    }

    /**
     * Fetches every endpoint, disabled and deleted ones included. Call it outside any transaction.
     *
     * @param correlationId sent as {@value CorrelationIdFilter#HEADER}, so Management's log lines for the call carry it
     * @return the answer as read, unchecked; {@code null} if it had no body
     * @throws RestClientException if Management cannot be reached, answers with an error status or sends something
     *     that is not JSON. Its message can quote the URL and the response body, so never log it.
     */
    public @Nullable IngestionEndpointList fetchIngestionEndpoints(String correlationId) {
        return restClient
                .get()
                .uri(INGESTION_ENDPOINTS_PATH)
                .header(CorrelationIdFilter.HEADER, correlationId)
                .retrieve()
                .body(IngestionEndpointList.class);
    }

    /** Aborts a call still in flight, so shutdown does not wait for Management. */
    @Override
    public void destroy() {
        httpClient.shutdownNow();
    }

    private static String requireValidToken(@Nullable String token) {
        if (token == null || !VALID_TOKEN.matcher(token).matches()) {
            throw new IllegalStateException("HOOKFERRY_INTERNAL_TOKEN must be at least 43 characters from A-Z, a-z,"
                    + " 0-9 and -._~+/, from at least 32 random bytes (for example openssl rand -hex 32)");
        }
        return token;
    }
}
