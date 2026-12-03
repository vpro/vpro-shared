package nl.vpro.jackson2;

import java.io.IOException;
import java.time.Instant;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;
import com.fasterxml.jackson.databind.annotation.JsonSerialize;

import static org.assertj.core.api.Assertions.assertThat;

class InstantToSecondsFloatTimestampTest {

    public static class A {
        @JsonSerialize(using = InstantToSecondsFloatTimestamp.Serializer.class)
        @JsonDeserialize(using = InstantToSecondsFloatTimestamp.Deserializer.class)
        public Instant instant;
    }

    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void serializeKeepsMillis() throws IOException {
        A a = new A();
        a.instant = Instant.parse("2026-12-03T10:00:37.123Z");
        assertThat(mapper.writeValueAsString(a)).isEqualTo("{\"instant\":1796292037.123}");
    }

    @Test
    void deserializeKeepsFraction() throws IOException {
        A a = mapper.readValue("{\"instant\":1.5}", A.class);
        assertThat(a.instant).isEqualTo(Instant.ofEpochMilli(1500));
    }

    @Test
    void deserializeIsoString() throws IOException {
        A a = mapper.readValue("{\"instant\":\"2026-12-03T10:00:37.123Z\"}", A.class);
        assertThat(a.instant).isEqualTo(Instant.parse("2026-12-03T10:00:37.123Z"));
    }

    @Test
    void roundTrip() throws IOException {
        A a = new A();
        a.instant = Instant.parse("2026-12-03T10:00:37.123Z");
        A back = mapper.readValue(mapper.writeValueAsString(a), A.class);
        assertThat(back.instant).isEqualTo(a.instant);
    }
}
