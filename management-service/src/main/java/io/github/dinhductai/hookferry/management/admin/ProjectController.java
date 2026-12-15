package io.github.dinhductai.hookferry.management.admin;

import io.github.dinhductai.hookferry.management.endpoint.Project;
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
 * Projects in the admin API (M1-5), for the operator through the BFF. A project's version is its ETag, and every
 * change sends it back in If-Match. Contract: {@code docs/api/management-api.md}.
 */
@RestController
@RequestMapping("/api/management/projects")
class ProjectController {

    private final ProjectService service;

    ProjectController(ProjectService service) {
        this.service = service;
    }

    /** A list response: an object, so fields can be added later. */
    record ProjectList(List<Project> projects) {}

    /** The body of a create or rename. */
    record ProjectRequest(@Nullable String name) {}

    @GetMapping
    ProjectList list() {
        return new ProjectList(service.list());
    }

    @GetMapping("/{projectId}")
    ResponseEntity<Project> get(@PathVariable UUID projectId) {
        return withVersion(ResponseEntity.ok(), service.get(projectId));
    }

    @PostMapping
    ResponseEntity<Project> create(@RequestBody ProjectRequest request) {
        Project created = service.create(request.name());
        return withVersion(ResponseEntity.created(URI.create("/api/management/projects/" + created.id())), created);
    }

    @PatchMapping("/{projectId}")
    ResponseEntity<Project> rename(
            @PathVariable UUID projectId,
            @RequestHeader(name = HttpHeaders.IF_MATCH, required = false) @Nullable String ifMatch,
            @RequestBody ProjectRequest request) {
        Project renamed = service.rename(projectId, Versions.expected(ifMatch), request.name());
        return withVersion(ResponseEntity.ok(), renamed);
    }

    @DeleteMapping("/{projectId}")
    ResponseEntity<Void> delete(
            @PathVariable UUID projectId,
            @RequestHeader(name = HttpHeaders.IF_MATCH, required = false) @Nullable String ifMatch) {
        service.delete(projectId, Versions.expected(ifMatch));
        return ResponseEntity.noContent().build();
    }

    private static ResponseEntity<Project> withVersion(ResponseEntity.BodyBuilder response, Project project) {
        return response.eTag(Versions.etag(project.version())).body(project);
    }
}
