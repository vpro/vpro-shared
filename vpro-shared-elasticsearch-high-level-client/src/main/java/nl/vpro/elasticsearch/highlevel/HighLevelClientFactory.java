package nl.vpro.elasticsearch.highlevel;

import lombok.Getter;
import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.util.function.Consumer;

import jakarta.inject.Inject;

import org.apache.http.HttpHost;
import org.elasticsearch.client.*;

import nl.vpro.elasticsearchclient.ClientElasticSearchFactory;
import nl.vpro.elasticsearchclient.ESClientFactory;

/**
 */
@Slf4j
public class HighLevelClientFactory  implements ESClientFactory  {

    @Getter
    private final ClientElasticSearchFactory lowLevelFactory;

    private RestHighLevelClient client = null;

    @Inject
    public HighLevelClientFactory(ClientElasticSearchFactory lowLevelFactory) {
        this.lowLevelFactory = lowLevelFactory;
    }

    @Override
    public void setHosts(HttpHost... hosts) {
        this.lowLevelFactory.setHosts(hosts);
        invalidate();
    }

    @Override
    public RestClient client(String logName, Consumer<RestClient> callback) {
        return highLevelClient(logName).getLowLevelClient();
    }

    public RestHighLevelClient highLevelClient() {
        return highLevelClient(null);
    }

    public synchronized RestHighLevelClient highLevelClient(String logName){
        if (client == null) {
            client = constructClient(logName);
        }
        return client;
    }

    private RestHighLevelClient constructClient(String logName) {
        RestClientBuilder builder = lowLevelFactory.getClientBuilder();
        if (builder == null) {
            throw new IllegalStateException();
        }
        return new RestHighLevelClient(builder);
    }

    /**
     * Closes the cached high level client (it has its own low level client, built from the low level factory's builder),
     * and invalidates the low level factory, so a next call creates a new client with the current settings.
     */
    @Override
    public String invalidate() {
        closeHighLevelClient();
        return lowLevelFactory.invalidate();
    }

    @Override
    public void close() {
        closeHighLevelClient();
        lowLevelFactory.close();
    }

    private void closeHighLevelClient() {
        final RestHighLevelClient toClose;
        synchronized (this) {
            toClose = client;
            client = null;
        }
        if (toClose != null) {
            try {
                toClose.close();
            } catch (IOException e) {
                log.warn(e.getMessage(), e);
            }
        }
    }

    @Override
    public String toString() {
        return "highlevel["+ lowLevelFactory + "]";
    }

}
