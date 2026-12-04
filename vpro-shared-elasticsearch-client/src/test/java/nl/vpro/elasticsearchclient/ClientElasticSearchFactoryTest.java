package nl.vpro.elasticsearchclient;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;

import org.apache.http.HttpHost;
import org.elasticsearch.client.RestClient;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * @author Michiel Meeuwissen
 * @since 2.0
 */
public class ClientElasticSearchFactoryTest {


    @Test
    public void setHosts() {
        ClientElasticSearchFactory factory = new ClientElasticSearchFactory();
        factory.setHosts("hosta,hostb:9200");
        assertThat(factory.getHttpHosts()).containsExactly(
            new HttpHost("hosta", 9200),
            new HttpHost("hostb", 9200)
        );
    }

    @Test
    public void setHosts9201() {
        ClientElasticSearchFactory factory = new ClientElasticSearchFactory();
        factory.setHosts("(hosta,hostb):9201");
        assertThat(factory.getHttpHosts()).containsExactly(
            new HttpHost("hosta", 9201),
            new HttpHost("hostb", 9201)
        );
        assertThat(factory.getHosts()).isEqualTo("hosta:9201,hostb:9201");
    }

    @Test
    public void setHosts443() {

        ClientElasticSearchFactory factory = new ClientElasticSearchFactory();
        factory.setHosts("https://a.es.amazonaws.com,https://b.es.amazonaws.com:4043");
        assertThat(factory.getHttpHosts()).containsExactly(
            new HttpHost("a.es.amazonaws.com", -1, "https"),
            new HttpHost("b.es.amazonaws.com", 4043, "https")
        );

    }

    @Test
    public void setHostsDefault() {
        ClientElasticSearchFactory factory = new ClientElasticSearchFactory();
        factory.setHosts("");
        assertThat(factory.getHttpHosts()).containsExactly(
            new HttpHost("localhost", 9200)
        );
    }

    @Test
    void failedClientIsNotCached() throws Exception {
        try (ClientElasticSearchFactory factory = new ClientElasticSearchFactory()) {
            factory.setRegisterMBean(false);
            factory.setHosts("localhost:1"); // nothing listens there
            CompletableFuture<RestClient> first = factory.clientAsync("test", c -> {});
            assertThatThrownBy(first::get).isInstanceOf(ExecutionException.class);

            // the failed future is removed from the cache by a dependent stage, which may run just after get() returns
            long until = System.currentTimeMillis() + 5000;
            while (factory.getClients().contains("test") && System.currentTimeMillis() < until) {
                Thread.sleep(10);
            }
            assertThat(factory.getClients()).doesNotContain("test");
            CompletableFuture<RestClient> second = factory.clientAsync("test", c -> {});
            assertThat(second).isNotSameAs(first);
            assertThatThrownBy(second::get).isInstanceOf(ExecutionException.class);
        }
    }

}
