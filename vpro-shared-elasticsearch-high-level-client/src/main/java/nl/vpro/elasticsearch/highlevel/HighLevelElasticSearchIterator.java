package nl.vpro.elasticsearch.highlevel;

import lombok.Getter;
import lombok.Setter;
import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

import javax.management.ObjectName;

import org.apache.http.util.EntityUtils;
import org.apache.lucene.search.TotalHits;

import org.elasticsearch.action.search.*;
import org.elasticsearch.client.*;
import org.elasticsearch.ElasticsearchException;
import org.elasticsearch.common.bytes.BytesReference;
import org.elasticsearch.common.unit.TimeValue;
import org.elasticsearch.search.*;
import org.elasticsearch.search.builder.SearchSourceBuilder;
import org.jspecify.annotations.NonNull;
import org.meeuw.math.windowed.WindowedEventRate;

import com.fasterxml.jackson.databind.JsonNode;

import nl.vpro.elasticsearch.ElasticSearchIteratorInterface;
import nl.vpro.elasticsearchclient.ElasticSearchIterator;
import nl.vpro.elasticsearchclient.ElasticSearchOpaqueId;
import nl.vpro.jackson2.Jackson2Mapper;
import nl.vpro.jmx.MBeans;
import nl.vpro.util.ThreadPools;

/**
  * A wrapper around the Elastic Search scroll interface, to expose it as a simple {@link Iterator}
 * <pre>{@code
 *        try (ElasticSearchIterator<SearchHit> i = ElasticSearchIterator.searchHits(client)) {
 *        SearchSourceBuilder search = i.prepareSearchSource("pageupdates-publish");
 *        // fill your request here
 *
 *        i.start() // optional
 *
 *        i.forEachRemaining((node) -> {
 *             String url = node.get("url").textValue();
 *             if (i.getCount() % 1000 == 0) {
 *                 log.info("{}: {}", i.getCount(), url);
 *
 *             }
 *         });
 *         }
 *
 * }</pre>
 * @author Michiel Meeuwissen
 * @since 2.22
 */
@Slf4j
public class HighLevelElasticSearchIterator<T> implements ElasticSearchIteratorInterface<T>, HighLevelElasticSearchIteratorMXBean {

    private static final Jackson2Mapper LENIENT = Jackson2Mapper.getLenientInstance();

    private static long instances = 0;

    @Getter
    private final long instance = instances++;

    private final Function<SearchHit, T> adapt;
    private final RestHighLevelClient client;

    private SearchResponse response;
    @Getter
    private Long count = -1L;
    private SearchHits hits;
    private String scrollId;

    private boolean hasNext;
    private int i = -1;
    private T next;
    private boolean needsNext = true;
    private String[] indices;

    @Getter
    @Setter
    private String[] routing;

    @Getter
    private Instant start;

    @Getter
    private Duration duration = Duration.ofMillis(0);


    private SearchSourceBuilder searchSourceBuilder;

    private final Duration scrollContext;


    private Long totalSize = null;
    private TotalRelation totalRelation = TotalRelation.EQUAL_TO;

    private final Boolean requestVersion;

    @Getter
    private final WindowedEventRate rate;

    private final boolean closeRate;

    private final ObjectName objectName;

    @Getter
    @Setter
    private RequestOptions requestOptions;


    public static HighLevelElasticSearchIterator.Builder<SearchHit> searchHitsBuilder(RestHighLevelClient client) {
        return HighLevelElasticSearchIterator.<SearchHit>builder()
            .client(client);
    }

    public static HighLevelElasticSearchIterator<SearchHit> searchHits(RestHighLevelClient client) {
        return searchHitsBuilder(client).build();
    }

    public static HighLevelElasticSearchIterator<JsonNode> sources(RestHighLevelClient client) {
        return HighLevelElasticSearchIterator.<JsonNode>builder()
            .client(client)
            .adapt(adapterTo(JsonNode.class))
            .build();
    }

    @lombok.Builder(builderClassName = "Builder")
    @lombok.SneakyThrows
    protected HighLevelElasticSearchIterator(
        @lombok.NonNull RestHighLevelClient client,
        Function<SearchHit, T> adapt,
        Class<T> adaptTo,
        Duration scrollContext,
        String beanName,
        WindowedEventRate rateMeasurerer,
        List<String> routingIds,
        RequestOptions requestOptions,
        Boolean requestVersion,
        String opaqueId
    ) {
        this.adapt = adapterTo(adapt, adaptTo);
        this.client = client;
        this.scrollContext = scrollContext == null ? Duration.ofSeconds(30) : scrollContext;

        if (this.scrollContext.isNegative()) {
            throw new IllegalArgumentException();
        }

        if (beanName != null) {
            objectName = MBeans.registerBean(this, instance + "-" + beanName);
        } else {
            objectName = null;
        }

        this.rate = rateMeasurerer == null ? WindowedEventRate.builder()
                .bucketCount(5)
                .bucketDuration(Duration.ofMinutes(1))
                .build() : rateMeasurerer;

        this.closeRate = rateMeasurerer == null;

        this.routing = routingIds == null ? null : routingIds.toArray(new String[0]);
        String requestOpaqueId = ElasticSearchOpaqueId.withRequest(opaqueId);
        this.requestOptions = requestOpaqueId == null
            ? requestOptions == null ? RequestOptions.DEFAULT : requestOptions
            : (requestOptions == null ? RequestOptions.DEFAULT : requestOptions)
                .toBuilder()
                .addHeader("X-Opaque-Id", requestOpaqueId)
                .build();
        this.requestVersion = requestVersion;
    }


    public static <T> Function<SearchHit, T> adapterTo(Class<T> clazz) {
        return searchHit -> {
            try {
                return LENIENT
                    .readValue(BytesReference.toBytes(searchHit.getSourceRef()), clazz);
            } catch (Exception e) {
                log.warn("{}: {}", searchHit, e.getMessage());
                return null;

            }
        };
    }

    @SuppressWarnings("unchecked")
    private static <T> Function<SearchHit, T> adapterTo(Function<SearchHit, T> adapter, Class<T> clazz) {
        if (adapter != null && clazz != null) {
            throw new IllegalArgumentException();
        }
        if (clazz != null) {
            return  adapterTo(clazz);
        }
        if (adapter == null) {
            return searchHit -> (T) searchHit;
        }
        return adapter;
    }


    public SearchSourceBuilder prepareSearchSource(String... indices) {
        this.indices = indices;
        this.searchSourceBuilder = new SearchSourceBuilder();
        return this.searchSourceBuilder;
    }

    @Override
    public boolean hasNext() {
        findNext();
        return hasNext;
    }

    /**
     * Retrieves the first batch of results. From now on you can't modified the query any more.
     * This will also happen implicitely if you don't call this, but sometimes it make the code clearer when doing it explicitely.
     *
     */
    public void start() {
        if (response != null) {
            throw new IllegalStateException();
        } else {
            firstBatch();
        }
    }

    protected void findNext() {
        if (needsNext) {
            synchronized (this) {
                long start = System.nanoTime();
                try {
                    if (response == null) {
                        if (! firstBatch()) {
                            return;
                        }
                    }
                    i++;
                    boolean newHasNext = i < hits.getHits().length;
                    if (!newHasNext) {
                        nextBatch();
                    } else {
                        hasNext = true;
                    }
                    if (hasNext) {
                        next = adapt.apply(hits.getHits()[i]);
                    } else {
                        close();
                    }
                    needsNext = false;
                } finally {
                    duration = duration.plusNanos(System.nanoTime() - start);
                }
            }
        }
    }

    @Override
    public float getFraction() {
        if (start == null) {
            return 0f;
        }
        long total = Duration.between(start, Instant.now()).toMillis();
        long es = duration.toMillis();
        return (float) es / total;
    }

    protected boolean firstBatch() {
        if (searchSourceBuilder == null) {
            throw new IllegalStateException("prepareSearch not called");
        }
        try {
            SearchRequest searchRequest = new SearchRequest(indices, searchSourceBuilder);
            if (requestVersion != null) {
                searchSourceBuilder.version(requestVersion);
            }
            start = Instant.now();
            searchRequest.scroll(getScroll());
            response = client.search(searchRequest, requestOptions);

        } catch (IOException ioe) {
            //log.error(ioe.getMessage());
            throw new RuntimeException("For request " + searchSourceBuilder.toString() + ":" + ioe.getMessage(), ioe);

        }
        if (hits == null) {
            readResponse();
        }
        String newScrollId = response.getScrollId();
        if (newScrollId != null) {
            log.debug("Scroll id {} -> {}", scrollId, newScrollId);
            scrollId = newScrollId;
            SCROLL_IDS.add(scrollId);
        }

        TotalHits total = hits.getTotalHits();
        totalSize = total.value;
        if (totalSize == 0) {
            hasNext = false;
            needsNext = false;
            close();
            return false;
        }
        return true;

    }

    private Scroll getScroll() {
        return new Scroll(new TimeValue(scrollContext.toMillis(), TimeUnit.MILLISECONDS));
    }

    private void nextBatch() {
        if (scrollId != null) {
            try {
                SearchScrollRequest searchScrollRequest = new SearchScrollRequest(scrollId);
                searchScrollRequest.scroll(getScroll());
                response = client.scroll(searchScrollRequest, requestOptions);
                log.debug("New scroll");
                String newScrollId = response.getScrollId();
                if (!scrollId.equals(newScrollId)) {
                    log.info("new scroll id {}", newScrollId);
                    SCROLL_IDS.remove(scrollId);
                    scrollId = newScrollId;
                    SCROLL_IDS.add(scrollId);
                }
                readResponse();
                i = 0;
                hasNext = hits.getHits().length > 0;
            } catch (IOException | ElasticsearchException e) {
                // E.g. the scroll context expired (RestHighLevelClient throws ElasticsearchStatusException for that), or a 5xx.
                // Don't just stop: callers would think the iteration was complete, while it was not.
                log.warn("nextBatch:{}:{}", e.getClass().getName(), e.getMessage());
                hits = null;
                hasNext = false;
                needsNext = false;
                close();
                if (e instanceof IOException ioe) {
                    throw new UncheckedIOException("For request " + searchSourceBuilder + " (after " + count + " results): " + ioe.getMessage(), ioe);
                }
                throw (ElasticsearchException) e;
            }
        } else {
            log.warn("No scroll id found, so not possible to scroll next batch");
            hasNext = false;
        }
    }

    protected void readResponse() {
        hits = response.getHits();
        if (hits != null) {
            TotalHits total  = hits.getTotalHits();
            totalSize = total.value;
        }
    }

    @Override
    public T next() {
        findNext();
        if (!hasNext) {
            throw new NoSuchElementException();
        }
        count++;
        needsNext = true;
        rate.newEvent();
        return next;
    }


    @Override
    public @NonNull OptionalLong getSize() {
        findNext();
        return this.totalSize == null ? OptionalLong.empty() : OptionalLong.of(this.totalSize);
    }

    @Override
    public Optional<TotalRelation> getSizeQualifier() {
        findNext();
        if (hits != null) {
            TotalHits total  = hits.getTotalHits();
            this.totalRelation = TotalRelation.valueOf(total.relation.name());
            this.totalSize = total.value;
        }
        return Optional.ofNullable(this.totalRelation);
    }


    public SearchResponse getResponse() {
        findNext();
        return response;
    }

    @Override
    public String toString() {
        return client + " " + searchSourceBuilder + " " + count;
    }


    @Override
    public void close()  {
        if (objectName != null) {
            ThreadPools.backgroundExecutor.schedule(() -> MBeans.unregister(objectName), 2, TimeUnit.MINUTES);
        }
        if (closeRate) {
            rate.close();
        }
        if (scrollId != null) {
            try {
                ClearScrollRequest clearScrollRequest = new ClearScrollRequest();
                clearScrollRequest.addScrollId(scrollId);

                ClearScrollResponse clearScrollResponse = client.clearScroll(clearScrollRequest, requestOptions);

                if (clearScrollResponse.isSucceeded()) {
                    log.debug("Deleted {} {}", scrollId, clearScrollResponse);
                } else {
                    log.warn("Something wrong deleting scroll id {} {}", scrollId, clearScrollResponse);
                }
            } catch (ResponseException re) {
                if (re.getResponse().getStatusLine().getStatusCode() == 404) {
                    log.debug("Not found to delete");
                } else {
                    log.warn(re.getMessage());
                }
                EntityUtils.consumeQuietly(re.getResponse().getEntity());
            } catch (Exception e) {
                log.warn(e.getMessage());
            } finally {
                // whatever happened, we're not going to use it anymore. It will expire anyway.
                SCROLL_IDS.remove(scrollId);
                scrollId = null;
            }
        } else {
            log.debug("no need to close");
        }
    }

    @Override
    public double getSpeed() {
        return rate.getRate();
    }


    public static class Builder<T> extends ElasticSearchIterator.AbstractBuilder<T, HighLevelElasticSearchIterator.Builder<T>>  {

        public Builder() {

        }

    }
}
