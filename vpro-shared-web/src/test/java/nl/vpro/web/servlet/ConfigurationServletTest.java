package nl.vpro.web.servlet;


import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.HashMap;
import java.util.Map;

import org.junit.jupiter.api.Test;

import static nl.vpro.test.util.jackson3.Jackson3TestUtil.assertThatJson;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * @author Michiel Meeuwissen
 * @since 2.8
 */
class ConfigurationServletTest {

    @Test
    void serializesStringAndScalarConfigurationValues() throws IOException {
        ConfigurationServlet configurationServlet = new ConfigurationServlet();
        ByteArrayOutputStream bout = new ByteArrayOutputStream();
        Map<String, Object> props = new HashMap<>();
        props.put("a", "b");
        props.put("number", 3);
        props.put("enabled", true);
        props.put("missing", null);
        configurationServlet.write(null, bout, new HashMap<>(), props);
        assertThatJson(bout.toString()).isSimilarTo("{\"configuration\":{\"a\":\"b\",\"number\":3,\"enabled\":true,\"missing\":null}}");

        bout = new ByteArrayOutputStream();
        configurationServlet.write("bla", bout, new HashMap<>(), props);
        String output = bout.toString();
        String prefix = "var bla = ";
        assertThat(output).startsWith(prefix).endsWith(";");
        assertThatJson(output.substring(prefix.length(), output.length() - 1))
            .isSimilarTo("{\"configuration\":{\"a\":\"b\",\"number\":3,\"enabled\":true,\"missing\":null}}");


    }

}
