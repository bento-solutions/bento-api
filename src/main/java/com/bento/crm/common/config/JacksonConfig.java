package com.bento.crm.common.config;

import com.fasterxml.jackson.datatype.jdk8.Jdk8Module;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.fasterxml.jackson.module.paramnames.ParameterNamesModule;
import org.springframework.boot.autoconfigure.jackson.Jackson2ObjectMapperBuilderCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;

/**
 * Keeps jackson-module-kotlin out of the app's JSON mapper.
 *
 * <p>The Claude SDK (anthropic-java) brings Kotlin and jackson-module-kotlin onto the classpath for
 * its own mapper, and Spring then adds the Kotlin module to ours as a "well-known" module. The app
 * has no Kotlin classes, but the module still runs on every new type: its introspector takes a
 * kotlin-reflect lock while Jackson holds the {@code synchronized} serializer cache. On Java 21,
 * virtual threads blocked there pin their carrier threads, and on 2026-12-13 that froze every
 * request (two carriers pinned, the thread that had to take the lock next never scheduled).
 *
 * <p>So after Spring Boot's own customizer, the well-known modules are registered explicitly,
 * without Kotlin: the same Jdk8, java.time and parameter-names support as before, plus the
 * application's Module beans that Boot already put in the list.
 */
@Configuration
public class JacksonConfig {

    @Bean
    @Order(Ordered.LOWEST_PRECEDENCE)
    Jackson2ObjectMapperBuilderCustomizer noKotlinModule() {
        return builder -> builder.modules(modules -> {
            modules.add(0, new ParameterNamesModule());
            modules.add(0, new JavaTimeModule());
            modules.add(0, new Jdk8Module());
        });
    }
}
