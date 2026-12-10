package nl.vpro.elasticsearchclient;

import java.nio.charset.StandardCharsets;
import java.time.Duration;

import org.apache.http.entity.ContentType;
import org.apache.http.nio.entity.NStringEntity;
import org.elasticsearch.client.Request;
import org.elasticsearch.client.Response;
import org.elasticsearch.client.RestClient;
import org.junit.jupiter.api.Test;

import nl.vpro.jackson3.Jackson3Mapper;
import nl.vpro.logging.simple.SimpleLogger;
import org.meeuw.time.TimeUtils;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/**
 * @author Michiel Meeuwissen
 * @since ...
 */
class IndexHelperTest {

    @Test
    void handleResponse() {
        String logEntry = IndexHelper.handleResponse(Jackson3Mapper.getLenientInstance().reader().readTree("{\"_index\":\"apimedia-0\",\"_type\":\"_doc\",\"_id\":\"BINDINC_80586773\",\"status\":400,\"error\":{\"type\":\"strict_dynamic_mapping_exception\",\"reason\":\"mapping set to strict, dynamic introduction of [audioAttributes] within [scheduleEvents.avAttributes] is not allowed\"}}".getBytes(StandardCharsets.UTF_8)), "foo", "123");
        assertThat(logEntry).isEqualTo("status:400 {\"type\":\"strict_dynamic_mapping_exception\",\"reason\":\"mapping set to strict, dynamic introduction of [audioAttributes] within [scheduleEvents.avAttributes] is not allowed\"}");
    }

    @Test
    void refreshInterval() {
        String settings = """
            {"routing":{"allocation":{"include":{"_tier_preference":"data_content"}}},"refresh_interval":"-1","number_of_shards":"2","provided_name":"pageupdates-0","creation_date":"1699902855760","number_of_replicas":"0","uuid":"IQl8c50QRjSzgmhTl3jYYQ","version":{"created":"7140199"}}
            """;
        Duration duration = IndexHelper.getRefreshInterval(Jackson3Mapper.getInstance().reader().readTree(settings));
        assertThat(duration).isEqualTo(TimeUtils.MAX_DURATION);
    }

    @Test
    void refreshInterval2() {
        String settings = """
            {"routing":{"allocation":{"include":{"_tier_preference":"data_content"}}},"refresh_interval":"31s","number_of_shards":"2","provided_name":"pageupdates-0","creation_date":"1699902855760","number_of_replicas":"0","uuid":"IQl8c50QRjSzgmhTl3jYYQ","version":{"created":"7140199"}}
            """;
        Duration duration = IndexHelper.getRefreshInterval(Jackson3Mapper.getInstance().reader().readTree(settings));
        assertThat(duration).isEqualTo(Duration.ofSeconds(31));
    }

    @Test
    void malformedJsonResponseReturnsNull() {
        Response response = response("{malformed");

        assertThat(IndexHelper.read(mock(SimpleLogger.class), response, tools.jackson.databind.node.ObjectNode.class)).isNull();
    }

    @Test
    void malformedHealthJsonIsRetried() throws Exception {
        RestClient client = mock(RestClient.class);
        Response malformed = response("{malformed");
        Response healthy = response("{\"status\":\"green\"}");
        when(client.performRequest(any(Request.class))).thenReturn(malformed, healthy, healthy);

        IndexHelper.waitForHealth(client, mock(SimpleLogger.class), Duration.ofSeconds(10));

        verify(client, atLeast(3)).performRequest(any(Request.class));
    }

    private static Response response(String body) {
        Response response = mock(Response.class);
        when(response.getEntity()).thenReturn(new NStringEntity(body, ContentType.APPLICATION_JSON));
        return response;
    }
}




