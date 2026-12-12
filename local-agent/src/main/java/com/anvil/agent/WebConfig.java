package com.anvil.agent;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.CorsRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

@Configuration
public class WebConfig implements WebMvcConfigurer {
    @Value("${anvil.dashboard-origin:http://localhost:5173}")
    private String dashboardOrigin;

    @Override
    public void addCorsMappings(CorsRegistry registry) {
        registry.addMapping("/local/api/**")
                .allowedOrigins(dashboardOrigin)
                .allowedMethods("GET", "POST", "OPTIONS")
                .allowedHeaders("Content-Type")
                .allowCredentials(false)
                .maxAge(600);
    }
}
