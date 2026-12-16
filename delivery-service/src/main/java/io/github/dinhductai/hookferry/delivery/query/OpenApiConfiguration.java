package io.github.dinhductai.hookferry.delivery.query;

import io.swagger.v3.oas.annotations.OpenAPIDefinition;
import io.swagger.v3.oas.annotations.info.Info;
import io.swagger.v3.oas.annotations.servers.Server;
import io.swagger.v3.oas.models.media.Schema;
import java.lang.reflect.RecordComponent;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jspecify.annotations.Nullable;
import org.springdoc.core.customizers.OpenApiCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * The query API's OpenAPI 3.1 document, at {@code /v3/api-docs} and {@code /v3/api-docs.yaml}. The server is the
 * fixed {@code /}, so the document never repeats the {@code Host} a request sent.
 */
@Configuration(proxyBeanMethods = false)
@OpenAPIDefinition(
        info =
                @Info(
                        title = "HookFerry Delivery query API",
                        version = "1",
                        description =
                                "Stored webhooks with their delivery runs and attempts, for the Operations app. Local only"
                                        + " and unauthenticated until authentication arrives (M1-4)."),
        servers = @Server(url = "/"))
class OpenApiConfiguration {

    /** The response records, whose every property is always present, {@code null} where marked {@link Nullable}. */
    static final List<Class<? extends Record>> RESPONSES = List.of(
            EventList.class,
            EventSummary.class,
            LatestRun.class,
            LastAttempt.class,
            EventDetail.class,
            HeaderLine.class,
            EncodedBytes.class,
            RunDetail.class,
            AttemptDetail.class,
            RevealedEvent.class,
            RevealedEvent.RevealedAttempt.class);

    /**
     * Describes what the records' JSON really holds, which springdoc does not read from JSpecify: every property is
     * required, since it is always written, and a {@link Nullable} one may be {@code null}.
     */
    @Bean
    OpenApiCustomizer requiredAndNullableProperties() {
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
                    Schema<?> property = schema.getProperties().get(component.getName());
                    if (property == null) {
                        continue;
                    }
                    required.add(component.getName());
                    if (component.getAnnotatedType().isAnnotationPresent(Nullable.class)) {
                        schema.getProperties().put(component.getName(), nullable(property));
                    }
                }
                schema.setRequired(required);
            }
        };
    }

    /** {@code null} added to the property's types, or, for a reference, {@code anyOf} the reference and {@code null}. */
    private static Schema<?> nullable(Schema<?> property) {
        if (property.get$ref() != null) {
            Schema<Object> either = new Schema<>();
            either.setDescription(property.getDescription());
            either.setAnyOf(List.of(new Schema<>().$ref(property.get$ref()), new Schema<>().types(Set.of("null"))));
            return either;
        }
        Set<String> types = new LinkedHashSet<>(property.getTypes() == null ? Set.of() : property.getTypes());
        types.add("null");
        property.setTypes(types);
        if (property.getEnum() != null && !property.getEnum().contains(null)) {
            // The enum list springdoc builds is fixed-size: replace it with one that allows null too.
            @SuppressWarnings({"rawtypes", "unchecked"})
            Schema<Object> values = (Schema) property;
            List<Object> withNull = new ArrayList<>(values.getEnum());
            withNull.add(null);
            values.setEnum(withNull);
        }
        return property;
    }
}
