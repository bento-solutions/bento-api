package com.bento.crm.common.config;

import com.bento.crm.support.IntegrationTestBase;
import com.fasterxml.jackson.databind.AnnotationIntrospector;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The app's JSON mapper must not carry jackson-module-kotlin. The Claude SDK puts Kotlin on the
 * classpath and Spring then adds the module on its own; its reflection lock, taken inside Jackson's
 * synchronized serializer cache, deadlocked every request thread in production on 2026-12-13
 * (virtual threads pinned both carrier threads). The modules the app does use stay.
 */
class JsonMapperTest extends IntegrationTestBase {

    record Line(String label, BigDecimal amount, LocalDate due, Optional<String> note, String empty) {}

    @Autowired
    private ObjectMapper mapper;

    @Test
    void the_app_mapper_has_no_kotlin_module() {
        assertThat(mapper.getRegisteredModuleIds()).noneMatch(id -> String.valueOf(id).contains("kotlin"));
        List<AnnotationIntrospector> introspectors = List.copyOf(
                mapper.getSerializationConfig().getAnnotationIntrospector().allIntrospectors());
        assertThat(introspectors).noneMatch(i -> i.getClass().getName().contains("kotlin"));
    }

    @Test
    void dates_optionals_and_records_still_serialize_as_before() throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("at", Instant.parse("2026-12-14T08:30:00Z"));
        body.put("line", new Line("Fee", new BigDecimal("12.50"), LocalDate.of(2026, 12, 31), Optional.of("paid"), null));

        String json = mapper.writeValueAsString(body);

        assertThat(json).isEqualTo("{\"at\":\"2026-12-14T08:30:00Z\",\"line\":"
                + "{\"label\":\"Fee\",\"amount\":12.50,\"due\":\"2026-12-31\",\"note\":\"paid\"}}");
        Line back = mapper.readValue("{\"label\":\"Fee\",\"amount\":12.50,\"due\":\"2026-12-31\",\"note\":\"paid\"}", Line.class);
        assertThat(back.due()).isEqualTo(LocalDate.of(2026, 12, 31));
        assertThat(back.note()).contains("paid");
    }
}
