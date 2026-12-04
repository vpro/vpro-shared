package nl.vpro.elasticsearchclient;

import lombok.extern.slf4j.Slf4j;

import java.util.*;
import java.util.concurrent.*;

import org.elasticsearch.client.Request;
import org.elasticsearch.client.RestClient;
import org.junit.jupiter.api.*;
import org.testcontainers.junit.jupiter.Testcontainers;

import nl.vpro.test.opensearch.ElasticsearchContainer;

import static org.assertj.core.api.Assertions.assertThat;

@Slf4j
@Testcontainers(disabledWithoutDocker = true)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ClientElasticSearchFactoryContainerTest {

    ElasticsearchContainer es = new ElasticsearchContainer(true);

    ClientElasticSearchFactory factory;

    @BeforeEach
    void setup() {
        factory = new ClientElasticSearchFactory();
        factory.setRegisterMBean(false);
        factory.setHosts(es.getHttpHost());
    }

    @AfterEach
    void close() {
        factory.close();
    }

    @Test
    void usableAfterClose() throws Exception {
        RestClient first = factory.client("test", c -> {});
        assertThat(first.performRequest(new Request("GET", "/")).getStatusLine().getStatusCode()).isEqualTo(200);

        factory.close();
        assertThat(first.isRunning()).isFalse();

        // used to return the cached, closed, client
        RestClient second = factory.client("test", c -> {});
        assertThat(second).isNotSameAs(first);
        assertThat(second.isRunning()).isTrue();
        assertThat(second.performRequest(new Request("GET", "/")).getStatusLine().getStatusCode()).isEqualTo(200);
    }

    @Test
    void invalidateClosesClient() throws Exception {
        RestClient first = factory.client("test", c -> {});
        factory.invalidate();
        assertThat(first.isRunning()).isFalse();
        RestClient second = factory.client("test", c -> {});
        assertThat(second.isRunning()).isTrue();
    }

    @Test
    void concurrentCreationCreatesOneClient() throws Exception {
        int threads = 20;
        ExecutorService executor = Executors.newFixedThreadPool(threads);
        try {
            CountDownLatch go = new CountDownLatch(1);
            List<Future<RestClient>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                final String logName = "logger" + i;
                futures.add(executor.submit(() -> {
                    go.await();
                    return factory.client(logName, c -> {});
                }));
            }
            go.countDown();
            Set<RestClient> clients = Collections.newSetFromMap(new IdentityHashMap<>());
            for (Future<RestClient> f : futures) {
                clients.add(f.get(30, TimeUnit.SECONDS));
            }
            assertThat(clients).hasSize(1);
        } finally {
            executor.shutdownNow();
        }
    }
}
