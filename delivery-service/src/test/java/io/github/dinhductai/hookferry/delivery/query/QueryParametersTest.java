package io.github.dinhductai.hookferry.delivery.query;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.dinhductai.hookferry.delivery.query.InvalidQueryParameterException.Parameter;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class QueryParametersTest {

    @Test
    void takesFiftyWhenNoLimitIsSent() {
        assertThat(QueryParameters.limit(null)).isEqualTo(50);
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 2, 9, 10, 50, 99, 100, 199, 200})
    void acceptsAWholeNumberFromOneToTwoHundred(int limit) {
        assertThat(QueryParameters.limit(Integer.toString(limit))).isEqualTo(limit);
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "",
                " ",
                "0",
                "201",
                "999",
                "1000",
                "-1",
                "+5",
                "05",
                "050",
                "5 ",
                " 5",
                "5.0",
                "1e2",
                "0x10",
                "five",
                "5,6",
                "5,",
                ",5",
                "2147483648",
                "٥"
            })
    void refusesAnythingElse(String limit) {
        assertThatThrownBy(() -> QueryParameters.limit(limit))
                .isInstanceOf(InvalidQueryParameterException.class)
                .satisfies(e -> assertThat(((InvalidQueryParameterException) e).parameter())
                        .isEqualTo(Parameter.LIMIT));
    }

    @ParameterizedTest
    @ValueSource(strings = {"5c000000-0000-4000-8000-000000000003", "5C000000-ABCD-4EF0-8000-00000000000A"})
    void acceptsACanonicalUuidInEitherCase(String eventId) {
        assertThat(QueryParameters.eventId(eventId)).isEqualTo(UUID.fromString(eventId));
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "",
                "1-1-1-1-1",
                "5c000000000040008000000000000003",
                "{5c000000-0000-4000-8000-000000000003}",
                "5c000000-0000-4000-8000-0000000000031",
                "5c000000-0000-4000-8000-00000000003",
                " 5c000000-0000-4000-8000-000000000003",
                "5c000000-0000-4000-8000-00000000000g",
                "urn:uuid:5c000000-0000-4000-8000-000000000003",
                "test-only-not-an-id"
            })
    void refusesAnEventIdThatIsNotACanonicalUuid(String eventId) {
        assertThatThrownBy(() -> QueryParameters.eventId(eventId))
                .isInstanceOf(InvalidQueryParameterException.class)
                .hasMessage("Invalid EVENT_ID");
    }
}
