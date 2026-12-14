package com.rathan.riskmonitor.config;

import io.swagger.v3.oas.models.Components;
import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.info.Contact;
import io.swagger.v3.oas.models.info.Info;
import io.swagger.v3.oas.models.info.License;
import io.swagger.v3.oas.models.security.SecurityRequirement;
import io.swagger.v3.oas.models.security.SecurityScheme;
import io.swagger.v3.oas.models.servers.Server;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.List;

@Configuration
public class OpenApiConfig {

    @Bean
    public OpenAPI customOpenAPI() {
        final String securitySchemeName = "basicAuth";

        return new OpenAPI()
                .info(new Info()
                        .title("Transaction Risk Monitoring & Alerting System API")
                        .description("High-throughput risk monitoring API with real-time rule engine, ML anomaly detection, and stateful alert review workflow.")
                        .version("1.1.0")
                        .contact(new Contact().name("Rathan Paida").email("paidarajarathan@gmail.com"))
                        .license(new License().name("MIT")))
                // Relative server URL: behind CloudFront the app sees plain HTTP from the load balancer,
                // so an absolute URL would make Swagger UI call http:// from an https:// page
                .servers(List.of(new Server().url("/").description("Current host")))
                .addSecurityItem(new SecurityRequirement().addList(securitySchemeName))
                .components(new Components()
                        .addSecuritySchemes(securitySchemeName,
                                new SecurityScheme()
                                        .name(securitySchemeName)
                                        .type(SecurityScheme.Type.HTTP)
                                        .scheme("basic")));
    }
}
