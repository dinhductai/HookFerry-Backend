package io.github.dinhductai.hookferry.discovery;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.cloud.netflix.eureka.server.EnableEurekaServer;

/**
 * The Eureka registry of the discovery profile (M1-11). It runs alone: it neither registers itself nor copies the
 * registry from a peer. It holds names and addresses only, and is reached on the Compose network, never through the
 * edge. When it stops, the services keep routing with the registry they last fetched.
 */
@SpringBootApplication
@EnableEurekaServer
public class DiscoveryServerApplication {

    public static void main(String[] args) {
        SpringApplication.run(DiscoveryServerApplication.class, args);
    }
}
