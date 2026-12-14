package io.github.dinhductai.hookferry.management.admin;

import io.github.dinhductai.hookferry.management.endpoint.EndpointRepository;
import io.github.dinhductai.hookferry.management.endpoint.Project;
import io.github.dinhductai.hookferry.management.endpoint.ProjectRepository;
import io.github.dinhductai.hookferry.management.notification.ChangeOutbox;
import java.util.List;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** The admin API's project operations (FR-5). Every change checks the version the caller read. */
@Service
public class ProjectService {

    private final ProjectRepository projects;
    private final EndpointRepository endpoints;
    private final ChangeOutbox changes;

    public ProjectService(ProjectRepository projects, EndpointRepository endpoints, ChangeOutbox changes) {
        this.projects = projects;
        this.endpoints = endpoints;
        this.changes = changes;
    }

    @Transactional(readOnly = true)
    public List<Project> list() {
        return projects.findAll();
    }

    @Transactional(readOnly = true)
    public Project get(UUID id) {
        return projects.findById(id).orElseThrow(() -> RequestRefusedException.notFound("project"));
    }

    @Transactional
    public Project create(@Nullable String name) {
        return projects.insert(UUID.randomUUID(), Names.require(name));
    }

    @Transactional
    public Project rename(UUID id, long expectedVersion, @Nullable String name) {
        String valid = Names.require(name);
        return projects.rename(id, expectedVersion, valid).orElseThrow(() -> refusal(id));
    }

    /**
     * Deletes the project and every endpoint in it, in one transaction: the endpoints become tombstones, so their
     * ingest tokens stop working once the services' copies learn of it. Their events are kept (M1-5, Q1).
     */
    @Transactional
    public void delete(UUID id, long expectedVersion) {
        if (projects.markDeleted(id, expectedVersion).isEmpty()) {
            throw refusal(id);
        }
        endpoints.markAllDeletedInProject(id).forEach(changes::record);
    }

    /** Why a conditional change found no row: the project is gone (404), or at another version (412). */
    private RequestRefusedException refusal(UUID id) {
        return projects.findById(id).isPresent()
                ? RequestRefusedException.versionMismatch()
                : RequestRefusedException.notFound("project");
    }
}
