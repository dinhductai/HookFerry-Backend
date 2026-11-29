package io.github.dinhductai.hookferry.management.endpoint;

import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class ProjectRepository {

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
}
