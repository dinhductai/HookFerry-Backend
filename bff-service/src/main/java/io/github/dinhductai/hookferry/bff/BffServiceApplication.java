package io.github.dinhductai.hookferry.bff;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

/**
 * The dashboard's backend for frontend. The edge sends every {@code /api/} request here, and the BFF routes the ones it
 * knows to the service that answers them. Login, sessions and token relay arrive in M1-3 and M1-4; until then it holds
 * no state and checks no user.
 */
@SpringBootApplication
@ConfigurationPropertiesScan
public class BffServiceApplication {

    public static void main(String[] args) {
        SpringApplication.run(BffServiceApplication.class, args);
    }
}
