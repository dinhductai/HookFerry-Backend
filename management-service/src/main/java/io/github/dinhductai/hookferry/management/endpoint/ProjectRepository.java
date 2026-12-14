package io.github.dinhductai.hookferry.management.endpoint;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * Projects. A deleted project keeps its row, marked deleted, because its endpoints' tombstones point to it; every
 * method here but {@link #insertIfAbsent} ignores deleted projects.
 */
@Repository
public class ProjectRepository {

    private static final String SELECT_PROJECT = """
            select id, name, version, created_at
            from project
            where not deleted
            """;

    private final JdbcClient jdbc;

    public ProjectRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** Creates the project unless one with this ID exists. */
    public void insertIfAbsent(UUID id, String name) {
        jdbc.sql("insert into project (id, name) values (:id, :name) on conflict (id) do nothing")
                .param("id", id)
                .param("name", name)
                .update();
    }

    /** Every project, by name, then ID. */
    public List<Project> findAll() {
        return jdbc.sql(SELECT_PROJECT + "order by lower(name), id")
                .query(ProjectRepository::mapProject)
                .list();
    }

    public Optional<Project> findById(UUID id) {
        return jdbc.sql(SELECT_PROJECT + "and id = :id")
                .param("id", id)
                .query(ProjectRepository::mapProject)
                .optional();
    }

    /** Creates a project at version 1. */
    public Project insert(UUID id, String name) {
        return jdbc.sql("""
                        insert into project (id, name) values (:id, :name)
                        returning id, name, version, created_at
                        """)
                .param("id", id)
                .param("name", name)
                .query(ProjectRepository::mapProject)
                .single();
    }

    /**
     * Renames the project if it is still at {@code expectedVersion}, raising its version.
     *
     * @return the renamed project; empty if it does not exist, was deleted, or is at another version
     */
    public Optional<Project> rename(UUID id, long expectedVersion, String name) {
        return jdbc.sql("""
                        update project set name = :name, version = version + 1, updated_at = now()
                        where id = :id and version = :expectedVersion and not deleted
                        returning id, name, version, created_at
                        """)
                .param("id", id)
                .param("expectedVersion", expectedVersion)
                .param("name", name)
                .query(ProjectRepository::mapProject)
                .optional();
    }

    /**
     * Marks the project deleted if it is still at {@code expectedVersion}.
     *
     * @return the deleted version; empty if it does not exist, was deleted, or is at another version
     */
    public OptionalLong markDeleted(UUID id, long expectedVersion) {
        return jdbc.sql("""
                        update project set deleted = true, version = version + 1, updated_at = now()
                        where id = :id and version = :expectedVersion and not deleted
                        returning version
                        """)
                .param("id", id)
                .param("expectedVersion", expectedVersion)
                .query(Long.class)
                .optional()
                .map(OptionalLong::of)
                .orElseGet(OptionalLong::empty);
    }

    private static Project mapProject(ResultSet row, int rowNumber) throws SQLException {
        return new Project(
                row.getObject("id", UUID.class),
                row.getString("name"),
                row.getLong("version"),
                row.getObject("created_at", OffsetDateTime.class));
    }
}
