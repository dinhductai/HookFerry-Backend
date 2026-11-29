package io.github.dinhductai.hookferry.ingestion.config;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.dinhductai.hookferry.ingestion.config.ReconciliationFailure.Reason;
import java.io.IOException;
import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpTimeoutException;
import java.util.stream.Stream;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClientException;

class ReconciliationFailureTest {

    private static final String SECRET = "test-only-secret-in-a-message";

    @ParameterizedTest(name = "{0}")
    @MethodSource("failures")
    void namesTheReasonWithoutKeepingAnyExceptionMessage(String name, RuntimeException failure, Reason reason) {
        ReconciliationFailure described = ReconciliationFailure.of(failure);

        assertThat(described.reason()).isEqualTo(reason);
        assertThat(described.toString()).doesNotContain(SECRET);
    }

    static Stream<Arguments> failures() {
        return Stream.of(
                failure(
                        "401",
                        HttpClientErrorException.create(
                                HttpStatus.UNAUTHORIZED, SECRET, HttpHeaders.EMPTY, SECRET.getBytes(), null),
                        Reason.UNAUTHORIZED),
                failure(
                        "404",
                        HttpClientErrorException.create(
                                HttpStatus.NOT_FOUND, SECRET, HttpHeaders.EMPTY, SECRET.getBytes(), null),
                        Reason.ERROR_STATUS),
                failure("302", new UnexpectedStatusException(302), Reason.UNEXPECTED_STATUS),
                failure("read timeout", io(new HttpTimeoutException(SECRET)), Reason.TIMEOUT),
                failure("connect timeout", io(new HttpConnectTimeoutException(SECRET)), Reason.TIMEOUT),
                failure("refused", io(new ConnectException(SECRET)), Reason.UNREACHABLE),
                failure("socket timeout is not an interrupt", io(new SocketTimeoutException(SECRET)), Reason.IO_ERROR),
                failure(
                        "interrupted",
                        io(new IOException(SECRET, new InterruptedException(SECRET))),
                        Reason.INTERRUPTED),
                failure(
                        "unreadable body",
                        new RestClientException(SECRET, new HttpMessageNotReadableException(SECRET, null)),
                        Reason.INVALID_RESPONSE),
                failure("database", new DataIntegrityViolationException(SECRET), Reason.DATABASE),
                failure("anything else", new IllegalStateException(SECRET), Reason.UNEXPECTED));
    }

    private static Arguments failure(String name, RuntimeException failure, Reason reason) {
        return Arguments.of(name, failure, reason);
    }

    private static ResourceAccessException io(IOException cause) {
        return new ResourceAccessException(SECRET, cause);
    }
}
