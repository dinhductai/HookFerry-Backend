package io.github.dinhductai.hookferry.management.devseed;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.github.dinhductai.hookferry.management.endpoint.EndpointRepository;
import io.github.dinhductai.hookferry.management.endpoint.EndpointSettings;
import io.github.dinhductai.hookferry.management.endpoint.EndpointStatus;
import io.github.dinhductai.hookferry.management.endpoint.ProjectRepository;
import io.github.dinhductai.hookferry.management.endpoint.SourceType;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.InOrder;
import org.springframework.boot.DefaultApplicationArguments;

class DevSeederTest {

    private static final String SHORTEST_TOKEN = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
    private static final String LONGEST_TOKEN = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb";
    private static final String DESTINATION = "http://localhost:8099/hook";

    private final ProjectRepository projects = mock(ProjectRepository.class);
    private final EndpointRepository endpoints = mock(EndpointRepository.class);

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"", "   "})
    void requiresAToken(String token) {
        assertThatThrownBy(() -> seeder(token, DESTINATION))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("HOOKFERRY_DEV_SEED_TOKEN is required when HOOKFERRY_DEV_SEED_ENABLED is true");
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "too-short",
                "0123456789012345678901234567890123456789ab", // 42 characters
                "0123456789012345678901234567890123456789012345678901234567890123x", // 65 characters
                "0123456789012345678901234567890123456789/secret",
                "0123456789012345678901234567890123456789+secret=",
                "0123456789012345678901234567890123456789 secret"
            })
    void rejectsAMalformedTokenWithoutRepeatingIt(String token) {
        assertThatThrownBy(() -> seeder(token, DESTINATION))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageStartingWith("HOOKFERRY_DEV_SEED_TOKEN must be 43 to 64 letters, digits, '-' or '_'")
                .message()
                .doesNotContain(token);
    }

    @ParameterizedTest
    @ValueSource(strings = {SHORTEST_TOKEN, LONGEST_TOKEN, "Ab-_0123456789012345678901234567890123456789"})
    void acceptsTokensOfTheAllowedLengthAndCharacters(String token) {
        assertThat(seeder(token, DESTINATION)).isNotNull();
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"", "  "})
    void requiresADestination(String destination) {
        assertThatThrownBy(() -> seeder(SHORTEST_TOKEN, destination))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("HOOKFERRY_DEV_SEED_DESTINATION is required when HOOKFERRY_DEV_SEED_ENABLED is true");
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "ftp://localhost/secret-path",
                "localhost:8099/secret-path",
                "/secret-path",
                "http:///secret-path",
                "http://exa mple/secret-path"
            })
    void rejectsADestinationThatIsNotAnHttpUrlWithoutRepeatingIt(String destination) {
        assertThatThrownBy(() -> seeder(SHORTEST_TOKEN, destination))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("HOOKFERRY_DEV_SEED_DESTINATION must be an absolute http or https URL")
                .message()
                .doesNotContain("secret-path");
    }

    @Test
    void storesTheProjectThenTheEndpoint() {
        when(endpoints.upsert(expectedSettings())).thenReturn(OptionalLong.of(1));

        seeder(SHORTEST_TOKEN, "HTTPS://localhost:8099/hook").run(new DefaultApplicationArguments());

        InOrder order = inOrder(projects, endpoints);
        order.verify(projects).insertIfAbsent(DevSeeder.PROJECT_ID, "Development");
        order.verify(endpoints).isIngestTokenUsedByAnotherEndpoint(DevSeeder.ENDPOINT_ID, SHORTEST_TOKEN);
        order.verify(endpoints).upsert(expectedSettings());
    }

    @Test
    void refusesATokenThatAnotherEndpointUsesBeforeStoringIt() {
        when(endpoints.isIngestTokenUsedByAnotherEndpoint(DevSeeder.ENDPOINT_ID, SHORTEST_TOKEN))
                .thenReturn(true);
        DevSeeder seeder = seeder(SHORTEST_TOKEN, DESTINATION);

        assertThatThrownBy(() -> seeder.run(new DefaultApplicationArguments()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("HOOKFERRY_DEV_SEED_TOKEN is already the ingest token of another endpoint;"
                        + " choose another value")
                .message()
                .doesNotContain(SHORTEST_TOKEN);
        verify(endpoints, never()).upsert(any());
    }

    private static EndpointSettings expectedSettings() {
        return new EndpointSettings(
                DevSeeder.ENDPOINT_ID,
                DevSeeder.PROJECT_ID,
                "Development endpoint",
                SourceType.GENERIC,
                EndpointStatus.ACTIVE,
                SHORTEST_TOKEN,
                "HTTPS://localhost:8099/hook");
    }

    private DevSeeder seeder(String token, String destination) {
        return new DevSeeder(new DevSeedProperties(true, token, destination), projects, endpoints);
    }
}
