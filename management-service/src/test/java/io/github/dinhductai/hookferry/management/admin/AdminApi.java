package io.github.dinhductai.hookferry.management.admin;

import com.jayway.jsonpath.JsonPath;
import io.github.dinhductai.hookferry.management.TestTokens;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import org.jspecify.annotations.Nullable;

/** The admin API over real HTTP, as the BFF calls it: with the operator's token and JSON bodies. */
record AdminApi(int port) {

    record Answer(int status, String body, HttpResponse<String> response) {

        @Nullable String header(String name) {
            return response.headers().firstValue(name).orElse(null);
        }

        String problemType() {
            return JsonPath.read(body, "$.type");
        }
    }

    Answer send(String method, String path, @Nullable String ifMatch, @Nullable String json) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("Authorization", "Bearer " + TestTokens.operatorToken())
                .method(
                        method,
                        json == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(json));
        if (json != null) {
            request.header("Content-Type", "application/json");
        }
        if (ifMatch != null) {
            request.header("If-Match", ifMatch);
        }
        try (HttpClient client = HttpClient.newHttpClient()) {
            HttpResponse<String> response = client.send(request.build(), HttpResponse.BodyHandlers.ofString());
            return new Answer(response.statusCode(), response.body(), response);
        }
    }
}
