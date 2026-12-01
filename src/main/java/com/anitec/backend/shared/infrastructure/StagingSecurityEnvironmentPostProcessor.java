package com.anitec.backend.shared.infrastructure;

import com.anitec.backend.shared.infrastructure.security.StagingAccessKey;
import java.util.Map;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.context.config.ConfigDataEnvironmentPostProcessor;
import org.springframework.boot.env.EnvironmentPostProcessor;
import org.springframework.core.Ordered;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.Profiles;

/** Fail before beans/Flyway; staging privacy policy cannot be relaxed by property overrides. */
public class StagingSecurityEnvironmentPostProcessor implements EnvironmentPostProcessor, Ordered {
    @Override public int getOrder() { return ConfigDataEnvironmentPostProcessor.ORDER + 3; }

    @Override public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication application) {
        if (environment.acceptsProfiles(Profiles.of("academic"))) {
            if (!environment.acceptsProfiles(Profiles.of("prod"))
                    || environment.acceptsProfiles(Profiles.of("staging | dev | test"))) {
                throw new IllegalStateException("Academic requires prod and is incompatible with staging, dev and test");
            }
            environment.getPropertySources().addFirst(new MapPropertySource("academicPrivacyPolicy", Map.ofEntries(
                    Map.entry("management.endpoint.health.show-details", "never"),
                    Map.entry("management.endpoint.health.show-components", "never"),
                    Map.entry("management.endpoint.health.probes.enabled", "false"),
                    Map.entry("management.endpoints.web.exposure.include", "health"),
                    Map.entry("server.forward-headers-strategy", "none"),
                    Map.entry("identity.password-recovery.enabled", "false"),
                    Map.entry("springdoc.swagger-ui.enabled", "true"),
                    Map.entry("springdoc.swagger-ui.path", "/swagger-ui.html"),
                    Map.entry("springdoc.api-docs.path", "/v3/api-docs"),
                    Map.entry("springdoc.swagger-ui.persist-authorization", "false"),
                    Map.entry("springdoc.swagger-ui.query-config-enabled", "false"),
                    Map.entry("springdoc.swagger-ui.disable-swagger-default-url", "true"),
                    Map.entry("springdoc.api-docs.enabled", "true"))));
            return;
        }
        if (!StagingAccessKey.active(environment)) return;
        StagingAccessKey.validated(environment);
        environment.getPropertySources().addFirst(new MapPropertySource("stagingPrivacyPolicy", Map.of(
                "management.endpoint.health.show-details", "never",
                "management.endpoint.health.show-components", "never",
                "management.endpoint.health.probes.enabled", "false",
                "management.endpoints.web.exposure.include", "health",
                "springdoc.swagger-ui.enabled", "false",
                "springdoc.api-docs.enabled", "false")));
    }
}
