package io.github.dinhductai.hookferry.delivery.query;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class QueryStringMaskingTest {

    @ParameterizedTest
    @CsvSource(
            delimiterString = " -> ",
            value = {
                // Sensitive names: keywords anywhere, ignoring case, '-', '_' and '.'
                "token=test-only -> token=***",
                "access_token=test-only&x=1 -> access_token=***&x=1",
                "x=1&API-KEY=test-only -> x=1&API-KEY=***",
                "api_key=test-only -> api_key=***",
                "client.secret=test-only -> client.secret=***",
                "Password=test-only -> Password=***",
                "sessionId=test-only -> sessionId=***",
                "oauth_verifier=test-only -> oauth_verifier=***",
                "X-Signature=test-only -> X-Signature=***",
                // key, sig and code only exactly
                "key=test-only -> key=***",
                "KEY=test-only -> KEY=***",
                "sig=test-only -> sig=***",
                "code=test-only -> code=***",
                "monkey=1&keys=2&signal=3&zip_code=4&codes=5 -> monkey=1&keys=2&signal=3&zip_code=4&codes=5",
                // Percent-encoded names are classified decoded, and kept as received
                "%74oken=test-only -> %74oken=***",
                "%54%4F%4B%45%4E=test-only -> %54%4F%4B%45%4E=***",
                "api%5Fkey=test-only -> api%5Fkey=***",
                "k%65y=test-only -> k%65y=***",
                "access+token=test-only -> access+token=***",
                // Repeats, empty values, flags and empty parameters keep their places
                "token=a&token=&token=b -> token=***&token=&token=***",
                "&&token=a&& -> &&token=***&&",
                "flag&token -> flag&token",
                "= -> =",
                "a=1;token=test-only;b=2 -> a=1;token=***;b=2",
                // An encoded separator belongs to the value; it is no separator
                "a=1%26b%3D2&c=3 -> a=1%26b%3D2&c=3",
                "a%26token=test-only -> a%26token=***",
                // A value that holds a sensitive parameter, at any of three levels of encoding, is masked whole
                "redirect=https%3A%2F%2Fx.test%2Fcb%3Fa%3D1%26access_token%3Dtest-only -> redirect=***",
                "next=%2Fcb%3Bsig%3Dtest-only -> next=***",
                "next=%252Fcb%253Ftoken%253Dtest-only -> next=***",
                "next=%25252Fcb%25253Ftoken%25253Dtest-only -> next=***",
                "u=https%3A%2F%2Fuser%3Atest-only%40x.test%2F -> u=***",
                "u=https://user:test-only@x.test/ -> u=***",
                // Ordinary values are kept exactly
                "redirect=https%3A%2F%2Fx.test%2Fcb%3Fa%3D1 -> redirect=https%3A%2F%2Fx.test%2Fcb%3Fa%3D1",
                "q=caf%C3%A9&page=2 -> q=caf%C3%A9&page=2",
                "q=a+b&x=%E2%82%AC -> q=a+b&x=%E2%82%AC",
                "incoming=test-only-query -> incoming=test-only-query"
            })
    void masksSensitiveValuesAndKeepsEverythingElseAsReceived(String query, String masked) {
        assertThat(QueryStringMasking.mask(query)).isEqualTo(masked);
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                // Malformed percent-encoding in a name or a value
                "tok%en=test-only",
                "token%=test-only",
                "x=1&%zz=test-only",
                "x=50%&token=test-only",
                "x=%4",
                "x=%%41",
                // Not UTF-8 once decoded
                "x=%C3&token=test-only",
                "x=%FF",
                "%C0%AF=1",
                "x=%ED%A0%80",
                // Other scripts' digits are no hexadecimal digits
                "x=%٣٣"
            })
    void masksTheWholeQueryStringWhenItCannotBeClassified(String query) {
        assertThat(QueryStringMasking.mask(query)).isEqualTo("***");
    }

    @ParameterizedTest
    @CsvSource(
            delimiterString = " -> ",
            value = {
                // A name is classified at every level it decodes to, up to three, and kept as received
                "%2574oken=test-only-secret -> %2574oken=***",
                "%252574oken=test-only-secret&page=2 -> %252574oken=***&page=2",
                "x=1&%2541PI%255Fkey=test-only-secret -> x=1&%2541PI%255Fkey=***",
                // Exact names too, also as a part of a name that decodes to several
                "%256Bey=test-only-secret -> %256Bey=***",
                "a%26key=test-only-secret -> a%26key=***",
                "a%2526sig=test-only-secret&page=2 -> a%2526sig=***&page=2",
                // Ordinary names that decode further are kept, with the exact-match rule unchanged
                "%2541=1&page=2 -> %2541=1&page=2",
                "%256Beys=1&monkey=2 -> %256Beys=1&monkey=2",
                "%2570age=2 -> %2570age=2"
            })
    void classifiesANameAtEveryLevelItDecodesTo(String query, String masked) {
        assertThat(QueryStringMasking.mask(query)).isEqualTo(masked);
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                // A deeper level of a name is no UTF-8, or no valid escape
                "%25FF=1&page=2",
                "%25zz=1",
                "page=2&%25C3=1",
                "100%2525=1",
                // Still encoded after three levels
                "%25252574oken=test-only-secret",
                "%2525252541=1"
            })
    void masksTheWholeQueryStringWhenANameCannotBeClassifiedAtSomeLevel(String query) {
        assertThat(QueryStringMasking.mask(query)).isEqualTo("***");
    }

    @Test
    void masksAValueWhoseDeeperLevelCannotBeDecoded() {
        // %25 decodes to '%', which on its own is no valid escape at the next level.
        assertThat(QueryStringMasking.mask("discount=50%25&x=1")).isEqualTo("discount=***&x=1");
        assertThat(QueryStringMasking.mask("x=%2525252541")).isEqualTo("x=***");
    }

    @Test
    void keepsNoQueryStringAndAnEmptyOneApart() {
        assertThat(QueryStringMasking.mask(null)).isNull();
        assertThat(QueryStringMasking.mask("")).isEmpty();
    }

    @Test
    void decodesStrictlyAsUtf8WithPlusAsASpace() {
        assertThat(QueryStringMasking.decode("a+b%20c%E2%82%AC")).isEqualTo("a b c€");
        assertThat(QueryStringMasking.decode("café")).isEqualTo("café");
        assertThat(QueryStringMasking.decode("%e2%82%ac")).isEqualTo("€");
        assertThat(QueryStringMasking.decode("%E2%82")).isNull();
        assertThat(QueryStringMasking.decode("%G1")).isNull();
        assertThat(QueryStringMasking.decode("%")).isNull();
    }
}
