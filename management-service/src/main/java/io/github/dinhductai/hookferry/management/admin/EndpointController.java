package io.github.dinhductai.hookferry.management.admin;

import java.net.URI;
import java.util.List;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Endpoints in the admin API (M1-5). An endpoint's config_version is its ETag, and every change sends it back in
 * If-Match. Contract: {@code docs/api/management-api.md}.
 */
@RestController
@RequestMapping("/api/management")
class EndpointController {

    private static final String IF_MATCH = HttpHeaders.IF_MATCH;

    private final EndpointService service;

    EndpointController(EndpointService service) {
        this.service = service;
    }

    record EndpointList(List<EndpointView> endpoints) {}

    /** A create's body; the name and the destination are required, and a delivery setting left out gets its default. */
    record CreateRequest(
            @Nullable String name,
            @Nullable String destinationUrl,
            @Nullable Integer maxAttempts,
            @Nullable Integer timeoutSeconds,
            @Nullable Integer maxConcurrentAttempts) {

        DeliveryChange delivery() {
            return new DeliveryChange(maxAttempts, timeoutSeconds, maxConcurrentAttempts);
        }
    }

    /** An edit's body; a value left out stays as it is. */
    record EditRequest(
            @Nullable String name,
            @Nullable String destinationUrl,
            @Nullable Integer maxAttempts,
            @Nullable Integer timeoutSeconds,
            @Nullable Integer maxConcurrentAttempts) {

        DeliveryChange delivery() {
            return new DeliveryChange(maxAttempts, timeoutSeconds, maxConcurrentAttempts);
        }
    }

    @GetMapping("/projects/{projectId}/endpoints")
    EndpointList list(@PathVariable UUID projectId) {
        return new EndpointList(service.listInProject(projectId));
    }

    @PostMapping("/projects/{projectId}/endpoints")
    ResponseEntity<EndpointView> create(@PathVariable UUID projectId, @RequestBody CreateRequest request) {
        EndpointView created = service.create(projectId, request.name(), request.destinationUrl(), request.delivery());
        return withVersion(ResponseEntity.created(URI.create("/api/management/endpoints/" + created.id())), created);
    }

    @GetMapping("/endpoints/{endpointId}")
    ResponseEntity<EndpointView> get(@PathVariable UUID endpointId) {
        return withVersion(ResponseEntity.ok(), service.get(endpointId));
    }

    @PatchMapping("/endpoints/{endpointId}")
    ResponseEntity<EndpointView> edit(
            @PathVariable UUID endpointId,
            @RequestHeader(name = IF_MATCH, required = false) @Nullable String ifMatch,
            @RequestBody EditRequest request) {
        long expected = Versions.expected(ifMatch);
        return withVersion(
                ResponseEntity.ok(),
                service.edit(endpointId, expected, request.name(), request.destinationUrl(), request.delivery()));
    }

    @PostMapping("/endpoints/{endpointId}/disable")
    ResponseEntity<EndpointView> disable(
            @PathVariable UUID endpointId, @RequestHeader(name = IF_MATCH, required = false) @Nullable String ifMatch) {
        return withVersion(ResponseEntity.ok(), service.setEnabled(endpointId, Versions.expected(ifMatch), false));
    }

    @PostMapping("/endpoints/{endpointId}/enable")
    ResponseEntity<EndpointView> enable(
            @PathVariable UUID endpointId, @RequestHeader(name = IF_MATCH, required = false) @Nullable String ifMatch) {
        return withVersion(ResponseEntity.ok(), service.setEnabled(endpointId, Versions.expected(ifMatch), true));
    }

    @PostMapping("/endpoints/{endpointId}/rotate-token")
    ResponseEntity<EndpointView> rotateToken(
            @PathVariable UUID endpointId, @RequestHeader(name = IF_MATCH, required = false) @Nullable String ifMatch) {
        return withVersion(ResponseEntity.ok(), service.rotateToken(endpointId, Versions.expected(ifMatch)));
    }

    @DeleteMapping("/endpoints/{endpointId}")
    ResponseEntity<Void> delete(
            @PathVariable UUID endpointId, @RequestHeader(name = IF_MATCH, required = false) @Nullable String ifMatch) {
        service.delete(endpointId, Versions.expected(ifMatch));
        return ResponseEntity.noContent().build();
    }

    private static ResponseEntity<EndpointView> withVersion(ResponseEntity.BodyBuilder response, EndpointView view) {
        return response.eTag(Versions.etag(view.version())).body(view);
    }
}
