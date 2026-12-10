package nl.vpro.rs.client;

import tools.jackson.databind.json.JsonMapper;

import jakarta.ws.rs.core.MediaType;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class JacksonContextResolverTest {

    @Test
    void configuredMapperIsUsedByProvider() {
        JsonMapper mapper = JsonMapper.builder().build();
        TestResolver resolver = new TestResolver(mapper);

        assertThat(resolver.getContext(String.class)).isSameAs(mapper);
        assertThat(resolver.locatedMapper(String.class)).isSameAs(mapper);
    }

    private static class TestResolver extends JacksonContextResolver {
        private TestResolver(JsonMapper mapper) {
            super(mapper);
        }

        private JsonMapper locatedMapper(Class<?> objectType) {
            return _locateMapperViaProvider(objectType, MediaType.APPLICATION_JSON_TYPE);
        }
    }
}