package nl.vpro.elasticsearchclient;

import lombok.extern.slf4j.Slf4j;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Duration;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.concurrent.atomic.AtomicLong;

import org.elasticsearch.client.Request;
import org.elasticsearch.client.RestClient;
import org.junit.jupiter.api.*;
import org.meeuw.collections.MaxOffsetIterator;
import org.testcontainers.junit.jupiter.Testcontainers;

import nl.vpro.elasticsearch.Constants;
import nl.vpro.elasticsearch.CreateIndex;
import nl.vpro.elasticsearch.ElasticSearchIteratorInterface;
import nl.vpro.test.opensearch.ElasticsearchContainer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.meeuw.functional.Optionals.boxed;

/**
 * @author Michiel Meeuwissen
 * @since 0.47
 */
@SuppressWarnings("OptionalGetWithoutIsPresent")
@Slf4j
@Testcontainers(disabledWithoutDocker = true)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ElasticSearchIteratorContainerTest {



    ElasticsearchContainer es = new ElasticsearchContainer(true);


    static int ID  = 0;
    public static class A {
        public String id = String.valueOf(ID++);
        public String title;
        public int value;
        public A(String title, int value) {
            this.title = title;
            this.value = value;

        }
    }


    RestClient client;
    IndexHelper helper;

    String index = "test-" + System.currentTimeMillis();
    int numberOfObjects = 5000;
    @BeforeEach
    public void setup() {

        client = RestClient.builder(
            es.getHttpHost())
            .build();

        helper = IndexHelper.builder()
            .log(log)
            .client((logName, callback) -> client)
            .settingsResource("/setting.json")
            .mappingResource("/test.json")
            .indexName(index)
            .build();
        log.info("Version: {}", helper.getVersionNumber());

        helper.createIndexIfNotExists(CreateIndex.FOR_TEST);
        index = helper.getIndexName();
        for (int i = 0; i < numberOfObjects; i++) {
            A a = new A("bla " + i, i);
            helper.index(a.id, a);
        }
        helper.refresh();

    }
    @AfterEach
    public void shutdown() {
        helper.deleteIndex();
    }

    @Test
    @Disabled
    void test() {
        try (ElasticSearchIterator<String> i = ElasticSearchIterator
            .<String>builder()
            .client(client)
            .adapt(jsonNode -> jsonNode.get(Constants.Fields.ID).stringValue())
            .build()) {
            ObjectNode search = i.prepareSearch("pageupdates-publish");
            QueryBuilder.asc(search, "lastPublished");
            ObjectNode query = search.withObject(Constants.P_QUERY);
            QueryBuilder.mustTerm(query, "broadcasters", "VPRO");

            i.forEachRemaining((u) -> {
                if (i.getCount() % 1000 == 0) {
                    log.info("{}/{}: {} (eta: {})", i.getCount(), boxed(i.getTotalSize()).orElse(null), u,
                        i.getETA().map(eta -> eta.atZone(ZoneId.of("Europe/Amsterdam")).toLocalDateTime().truncatedTo(ChronoUnit.SECONDS)).orElse(null)
                    );
                }
            });
        }

     }


    @Test
    @Disabled
    void sources() {
        try (ElasticSearchIterator<JsonNode> i = ElasticSearchIterator.sources(client)) {
            i.setJsonRequests(false);
            JsonNode search = i.prepareSearch("pageupdates-publish");
            i.forEachRemaining((node) -> {
                String url = node.get("url").stringValue();
                if (i.getCount() % 1000 == 0) {
                    log.info("{}: {}", i.getCount(), url);

                }
            });
        }
    }

    @Test
    void all() {
        try (ElasticSearchIterator<JsonNode> i = ElasticSearchIterator
            .sourcesBuilder(client)
            .jsonRequests(false)
            .build()
        ) {
            i.setJsonRequests(true);

            ObjectNode search = i.prepareSearch(index);
            //ObjectNode query = search.with("query");

            AtomicLong count = new AtomicLong(0);
            i.forEachRemaining((node) -> {
                log.debug("{}/{}: {}", i.getCount(), i.getTotalSize().orElseThrow(), node);
                count.incrementAndGet();
            });
            assertThat(count.get()).isEqualTo(numberOfObjects);
        }
    }

    @Test
    void maxed() throws Exception {
        AtomicLong count = new AtomicLong(0);

        try (ElasticSearchIterator<JsonNode> i = ElasticSearchIterator
            .sourcesBuilder(client)
            .jsonRequests(false)
            .build()
        ) {
            i.setJsonRequests(true);

            ObjectNode search = i.prepareSearch(index);
            //ObjectNode query = search.with("query");
            try (MaxOffsetIterator<JsonNode> j = MaxOffsetIterator.<JsonNode>builder()
                .wrapped(i)
                .max(2)
                .build()) {

                j.forEachRemaining((node) -> count.incrementAndGet());
            }
        }
        assertThat(count.get()).isEqualTo(2);
    }

    @Test
    void scrollContextBelowOneMinute() {
        // used to be sent as '0m', so the scroll context expired immediately, and the iteration silently stopped after the first batch
        try (ElasticSearchIterator<JsonNode> i = ElasticSearchIterator
            .sourcesBuilder(client)
            .scrollContext(Duration.ofSeconds(30))
            .build()
        ) {
            ObjectNode search = i.prepareSearch(index);
            search.put("size", 100);
            AtomicLong count = new AtomicLong(0);
            i.forEachRemaining((node) -> count.incrementAndGet());
            assertThat(count.get()).isEqualTo(numberOfObjects);
        }
    }

    @Test
    void lostScrollContextThrows() throws IOException {
        try (ElasticSearchIterator<JsonNode> i = ElasticSearchIterator
            .sourcesBuilder(client)
            .build()
        ) {
            ObjectNode search = i.prepareSearch(index);
            search.put("size", 100);
            AtomicLong count = new AtomicLong(0);
            for (int j = 0; j < 150; j++) {
                i.next();
                count.incrementAndGet();
            }
            // as if it expired
            client.performRequest(new Request("DELETE", "/_search/scroll/_all"));

            assertThatThrownBy(() -> i.forEachRemaining((node) -> count.incrementAndGet()))
                .isInstanceOf(UncheckedIOException.class);
            assertThat(count.get()).isEqualTo(200);
            assertThat(i.hasNext()).isFalse();
        }
    }

    @Test
    void withoutScrollContext() {
        try (ElasticSearchIterator<JsonNode> i = ElasticSearchIterator
            .sourcesBuilder(client)
            .scrollContext(Duration.ofSeconds(-1))
            .build()
        ) {
            ObjectNode search = i.prepareSearch(index);
            search.put("size", 100);
            // only allowed without scroll
            search.put("track_total_hits", 10);
            AtomicLong count = new AtomicLong(0);
            i.forEachRemaining((node) -> count.incrementAndGet());
            // no scrolling, so just the first batch
            assertThat(count.get()).isEqualTo(100);
            assertThat(i.getTotalSize()).hasValue(10);
            assertThat(i.getSizeQualifier()).hasValue(ElasticSearchIteratorInterface.TotalRelation.GREATER_THAN_OR_EQUAL_TO);
        }
    }

    @Test
    void fractionBeforeStart() {
        try (ElasticSearchIterator<JsonNode> i = ElasticSearchIterator
            .sourcesBuilder(client)
            .build()
        ) {
            i.prepareSearch(index);
            assertThat(i.getFraction()).isZero();
            assertThat(i.getStartDate()).isNull();
        }
    }

}
