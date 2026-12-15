package io.github.dinhductai.hookferry.management.admin;

import io.github.dinhductai.hookferry.management.endpoint.Project;
import io.swagger.v3.oas.annotations.OpenAPIDefinition;
import io.swagger.v3.oas.annotations.enums.SecuritySchemeType;
import io.swagger.v3.oas.annotations.info.Info;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.security.SecurityScheme;
import io.swagger.v3.oas.annotations.servers.Server;
import io.swagger.v3.oas.models.media.Schema;
import java.lang.reflect.RecordComponent;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.springdoc.core.customizers.OpenApiCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * The admin API's OpenAPI 3.1 document, at {@code /v3/api-docs} and {@code /v3/api-docs.yaml} (M1-5). The server is
 * the fixed {@code /}, so the document never repeats the {@code Host} a request sent.
 */
@Configuration(proxyBeanMethods = false)
@OpenAPIDefinition(
        info =
                @Info(
                        title = "HookFerry Management admin API",
                        version = "1",
                        description = "Projects and endpoints, for the Operations app through the BFF. Every change"
                                + " sends the version it read in If-Match; the answer's ETag is the new one."),
        servers = @Server(url = "/"),
        security = @SecurityRequirement(name = "operator"))
@SecurityScheme(
        name = "operator",
        type = SecuritySchemeType.HTTP,
        scheme = "bearer",
        bearerFormat = "JWT",
        description = "The operator's access token, with the realm role hookferry-admin; the BFF relays it.")
class OpenApiConfiguration {

    /** The response records, whose every property is always present. */
    static final List<Class<? extends Record>> RESPONSES = List.of(
            Project.class,
            ProjectController.ProjectList.class,
            EndpointView.class,
            EndpointController.EndpointList.class);

    /** Every property of a response record is required, since it is always written; springdoc does not say so. */
    @Bean
    OpenApiCustomizer requiredResponseProperties() {
        return openApi -> {
            @SuppressWarnings("rawtypes")
            Map<String, Schema> schemas = openApi.getComponents().getSchemas();
            for (Class<? extends Record> response : RESPONSES) {
                Schema<?> schema = schemas.get(response.getSimpleName());
                if (schema == null || schema.getProperties() == null) {
                    continue;
                }
                List<String> required = new ArrayList<>();
                for (RecordComponent component : response.getRecordComponents()) {
                    if (schema.getProperties().containsKey(component.getName())) {
                        required.add(component.getName());
                    }
                }
                schema.setRequired(required);
            }
        };
    }
}
