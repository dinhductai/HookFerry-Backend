package io.github.dinhductai.hookferry.delivery.dispatch;

/**
 * The fixed reason codes an attempt stores in {@code delivery_attempt.error_detail} and logs. They replace exception
 * messages, which can quote a destination, a header or a response.
 */
enum ErrorDetail {

    // BLOCKED: refused before any network activity.
    /** The destination is not an absolute URI with a server host and a valid port. */
    INVALID_DESTINATION,
    /** The destination's scheme is neither http nor https. */
    UNSUPPORTED_SCHEME,
    /** The destination carries user information, such as {@code user:password@}. */
    USER_INFO_NOT_ALLOWED,
    /** The destination's host is not on the allow-list. */
    HOST_NOT_ALLOWED,
    /**
     * An address of the destination's host, or the IP literal itself, is one the SSRF guard does not allow (M1-6):
     * checked when the attempt resolves the host, before any connection.
     */
    DESTINATION_BLOCKED,
    /** A stored header cannot be sent unchanged: its name is no token, or its value holds a character beyond ASCII. */
    UNSENDABLE_HEADER,
    /** The HTTP client refused to build or start the request. */
    UNSENDABLE_REQUEST,

    // TIMEOUT
    /** No connection within the connect timeout. */
    CONNECT_TIMEOUT,
    /** No response status and headers within the request deadline. */
    RESPONSE_TIMEOUT,

    // CONNECTION_ERROR
    /** The destination's host has no address: DNS answered no record, or could not be asked (M1-6). */
    DNS_FAILED,
    /** The connection could not be opened: refused or unreachable. */
    CONNECT_FAILED,
    /** The destination's certificate is untrusted, expired or for another host name (M2-1; TLS_FAILED before). */
    TLS_CERTIFICATE_INVALID,
    /** The TLS handshake failed for a reason other than the certificate. */
    TLS_FAILED,
    /** The connection failed before a response status arrived; the destination may have processed the request. */
    CONNECTION_LOST,
    /** The exchange failed in a way the sender does not classify. */
    UNEXPECTED_FAILURE,

    // With the response status: the status decides the outcome, the excerpt holds what was read.
    /** The request deadline passed while the excerpt of the response body was being read. */
    RESPONSE_BODY_TIMEOUT,
    /** Reading the excerpt of the response body failed. */
    RESPONSE_BODY_FAILED,

    // INTERRUPTED
    /** The run's lease expired before its attempt was recorded; lease recovery queued the run again. */
    LEASE_EXPIRED
}
