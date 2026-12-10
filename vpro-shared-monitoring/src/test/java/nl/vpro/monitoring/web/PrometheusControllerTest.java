package nl.vpro.monitoring.web;

import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;

import java.io.IOException;
import java.io.OutputStream;

import jakarta.servlet.ServletOutputStream;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletResponse;

import org.junit.jupiter.api.*;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.*;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.junit.jupiter.SpringExtension;
import org.springframework.test.context.web.WebAppConfiguration;

import nl.vpro.monitoring.config.MonitoringProperties;
import nl.vpro.monitoring.domain.Health;
import nl.vpro.monitoring.endpoints.ManageFilter;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@ExtendWith(SpringExtension.class)
@WebAppConfiguration
@ContextConfiguration(classes = TestSetup.class)
class PrometheusControllerTest {

    @Autowired
    private PrometheusMeterRegistry meterRegistry;

    @Autowired
    ManageFilter manageFilter;

    @BeforeAll
    public static void init() {
        System.setProperty("MONITORING_PASSWORD", "admin2k");
    }

    @BeforeEach
    public void setup() throws ServletException {
        meterRegistry.counter("test").increment();
        manageFilter.init(new MockFilterConfig());
    }

    @Test
    void initialValues() throws IOException {
        // Pragmatic testing of initial values. Using #wac and #mockMvc is more or less impossible.
        HealthController healthController = new HealthController();
        healthController.monitoringProperties = new MonitoringProperties();
        healthController.monitoringProperties.setUser("foo");
        healthController.monitoringProperties.setPassword("bar");
        healthController.monitoringProperties.setHealthPermitAll(true);
        healthController.monitoringProperties.init();

        healthController.request = new MockHttpServletRequest();
        healthController.response = new MockHttpServletResponse();

        ResponseEntity<Health> response = healthController.health();
        assertThat(response.getStatusCode().value()).isEqualTo(503);
        assertThat(response.getBody()).isNotNull();
        assertThat(response.getBody().status()).isEqualTo(503);
        assertThat(response.getBody().message()).isEqualTo("Application starting");
    }

    @ParameterizedTest
    @ValueSource(strings = {"/prometheus", "/metrics"})
    void metrics(String endpoint) throws Exception {

        String expected =
                        """
                        # HELP test_total \s
                        # TYPE test_total counter
                        test_total""";
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setAsyncSupported(true);
        request.addHeader("Authorization", "Basic bWFuYWdlcjphZG1pbjJr");
        request.setContentType("text/plain");
        request.setServletPath("/manage" + endpoint);

        MockHttpServletResponse response = new MockHttpServletResponse();
        FilterChain chain = Mockito.mock(FilterChain.class);


        manageFilter.doFilter(request, response, chain);

        // Wait for async executor to finish the prometheus scrape
        // The executor uses concurrent threads, so we need to poll until the response is written
        for (int i = 0; i < 50 && ! response.isCommitted(); i++) {
            Thread.sleep(100);
        }

        assertThat(response.isCommitted()).isTrue();
        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(response.getContentType()).isEqualTo("text/plain; version=0.0.4; charset=utf-8");

        assertThat(response.getContentAsString()).contains(expected);
    }

    @Test
    void doesNotCloseServletOutputStream() throws IOException {
        ServletOutputStream outputStream = Mockito.mock(ServletOutputStream.class);
        HttpServletResponse response = Mockito.mock(HttpServletResponse.class);
        Mockito.when(response.getOutputStream()).thenReturn(outputStream);

        PrometheusController controller = new PrometheusController(() -> meterRegistry, new MonitoringProperties());
        controller.metrics(new MockHttpServletRequest(), response);

        Mockito.verify(outputStream, Mockito.atLeastOnce()).flush();
        Mockito.verify(outputStream, Mockito.never()).close();
    }

    @Test
    void handlesClientAbortWithNullMessage() throws IOException {
        PrometheusController controller = controllerFailingWith(new ClientAbortException());

        assertThat(controller.scrape(Mockito.mock(OutputStream.class))).isNotNull();
    }

    @Test
    void propagatesIOExceptionWithNullMessage() throws IOException {
        IOException exception = new IOException((String) null);
        PrometheusController controller = controllerFailingWith(exception);

        assertThatThrownBy(() -> controller.scrape(Mockito.mock(OutputStream.class)))
            .isSameAs(exception);
    }

    @Test
    void propagatesIOExceptionWhoseMessageContainsAborted() throws IOException {
        IOException exception = new IOException("operation aborted unexpectedly");
        PrometheusController controller = controllerFailingWith(exception);

        assertThatThrownBy(() -> controller.scrape(Mockito.mock(OutputStream.class)))
            .isSameAs(exception);
    }

    private PrometheusController controllerFailingWith(IOException exception) throws IOException {
        PrometheusMeterRegistry registry = Mockito.mock(PrometheusMeterRegistry.class);
        Mockito.doThrow(exception).when(registry).scrape(Mockito.any(OutputStream.class));
        return new PrometheusController(() -> registry, new MonitoringProperties());
    }

    private static class ClientAbortException extends IOException {
        private ClientAbortException() {
            super((String) null);
        }
    }
}
