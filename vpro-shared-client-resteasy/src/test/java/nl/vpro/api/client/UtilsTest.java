package nl.vpro.api.client;

import java.lang.reflect.Method;

import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class UtilsTest {

    @Path("/resource")
    interface Resource {
        @GET
        @Path("/sub")
        String get();
    }

    @Test
    void methodCallIncludesClassPath() throws NoSuchMethodException {
        Method method = Resource.class.getMethod("get");
        assertThat(Utils.methodCall(method, new Object[0])).startsWith("/resource/sub");
    }
}
