package nl.vpro.rs.client;

import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.jakarta.rs.json.JacksonXmlBindJsonProvider;

import jakarta.ws.rs.ext.ContextResolver;

import nl.vpro.jackson3.Jackson3Mapper;

/**
 * @author Michiel Meeuwissen
 * @since 2.0
 */
public class JacksonContextResolver extends JacksonXmlBindJsonProvider implements ContextResolver<JsonMapper> {

    private final JsonMapper mapper;

    public JacksonContextResolver() {
        this((ObjectMapper) null);
    }
    public JacksonContextResolver(ObjectMapper mapper) {
        this(asJsonMapper(mapper));
    }

    private JacksonContextResolver(JsonMapper mapper) {
        super(mapper, null);
        this.mapper = mapper;
    }

    private static JsonMapper asJsonMapper(ObjectMapper mapper) {
        if (mapper == null) {
            return Jackson3Mapper.LENIENT.mapper();
        }
        if (mapper instanceof JsonMapper jsonMapper) {
            return jsonMapper;
        }
        throw new IllegalArgumentException("Jackson 3 JAX-RS provider requires a JsonMapper");
    }

    @Override
    public JsonMapper getContext(Class<?> objectType) {
        return mapper;
    }
}

