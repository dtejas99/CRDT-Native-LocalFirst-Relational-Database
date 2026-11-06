package com.anvil.backend;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

/**
 * Entry point of the ANVIL backend.
 */
@SpringBootApplication
@ConfigurationPropertiesScan
public class AnvilApplication {

    public static void main(String[] args) {
        SpringApplication.run(AnvilApplication.class, args);
    }
}
