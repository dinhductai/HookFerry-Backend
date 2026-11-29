package io.github.dinhductai.hookferry.ingestion.intake;

/**
 * One header line as the servlet container handed it over. Tomcat groups lines by name: names in the order each first
 * arrived, and each name's values in arrival order. The name keeps the case of its first occurrence.
 */
public record ReceivedHeader(String name, String value) {

    /** Names no value: a header may hold a secret, such as an Authorization value. */
    @Override
    public String toString() {
        return "ReceivedHeader[name=" + name + ", value=***]";
    }
}
