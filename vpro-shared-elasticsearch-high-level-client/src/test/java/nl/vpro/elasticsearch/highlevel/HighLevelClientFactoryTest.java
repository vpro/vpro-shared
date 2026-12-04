package nl.vpro.elasticsearch.highlevel;

import org.apache.http.HttpHost;
import org.elasticsearch.client.RestHighLevelClient;
import org.junit.jupiter.api.Test;

import nl.vpro.elasticsearchclient.ClientElasticSearchFactory;

import static org.assertj.core.api.Assertions.assertThat;

class HighLevelClientFactoryTest {

    private ClientElasticSearchFactory lowLevel() {
        ClientElasticSearchFactory lowLevel = new ClientElasticSearchFactory();
        lowLevel.setRegisterMBean(false);
        lowLevel.setHosts("localhost:9200");
        return lowLevel;
    }

    @Test
    void setHostsReplacesClient() {
        HighLevelClientFactory factory = new HighLevelClientFactory(lowLevel());
        RestHighLevelClient first = factory.highLevelClient();
        assertThat(first.getLowLevelClient().getNodes().get(0).getHost().getHostName()).isEqualTo("localhost");

        factory.setHosts(new HttpHost("otherhost", 9200));

        // the old client used to be kept (invalidate was a no op), pointing to the old host, and never closed
        assertThat(first.getLowLevelClient().isRunning()).isFalse();
        RestHighLevelClient second = factory.highLevelClient();
        assertThat(second).isNotSameAs(first);
        assertThat(second.getLowLevelClient().getNodes().get(0).getHost().getHostName()).isEqualTo("otherhost");
        factory.close();
        assertThat(second.getLowLevelClient().isRunning()).isFalse();
    }
}
