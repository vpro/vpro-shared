package nl.vpro.elasticsearch.highlevel;

import lombok.SneakyThrows;
import lombok.extern.slf4j.Slf4j;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.function.Function;

import org.elasticsearch.client.RestHighLevelClient;
import org.elasticsearch.common.bytes.BytesReference;
import org.elasticsearch.common.xcontent.*;
import org.elasticsearch.search.builder.SearchSourceBuilder;
import org.meeuw.math.windowed.WindowedEventRate;

import nl.vpro.elasticsearchclient.ElasticSearchIterator;
import nl.vpro.jackson3.Jackson3Mapper;

/**
 * Like a low level {@link ElasticSearchIterator}, but with a method {@link #prepareSearchSource}, so queries can be
 * constructed using 'high level' syntax. All other things, like the type to adapt are still json only.
 * @author Michiel Meeuwissen
 * @since 2.19
 */
@Slf4j
public class ExtendedElasticSearchIterator<T> extends ElasticSearchIterator<T> {

    private SearchSourceBuilder searchSourceBuilder;

    @lombok.Builder(builderClassName = "ExtendedBuilder", builderMethodName = "extendedBuilder")
    protected ExtendedElasticSearchIterator(
        @lombok.NonNull RestHighLevelClient client,
        Function<JsonNode, T> adapt,
        Class<T> adaptTo,
        Duration scrollContext,
        Boolean jsonRequests,
        Boolean requestVersion,
        String beanName,
        WindowedEventRate rateMeasurerer,
        List<String> routingIds,
        Boolean warnSortNotOnDoc,
        String opaqueId
    ) {
        super(
            client.getLowLevelClient(),
            adapt,
            adaptTo,
            scrollContext,
            null,
            false,
            jsonRequests,
            requestVersion,
            beanName,
            rateMeasurerer,
            routingIds,
            warnSortNotOnDoc,
            opaqueId);
    }


    public SearchSourceBuilder prepareSearchSource(String... indices)  {
        setIndices(Arrays.asList(indices));

        this.searchSourceBuilder = new SearchSourceBuilder();
        return this.searchSourceBuilder;
    }

    @SneakyThrows
    @Override
    protected boolean firstBatch() {
        if (searchSourceBuilder != null) {
            byte[] json = BytesReference.toBytes(XContentHelper.toXContent(searchSourceBuilder, XContentType.JSON, ToXContent.EMPTY_PARAMS, false));
            ObjectNode jsonNode = (ObjectNode) Jackson3Mapper.getLenientInstance().reader().readTree(json);
            request = jsonNode;
        }
        return super.firstBatch();
    }

    public static class ExtendedBuilder<T> extends ElasticSearchIterator.AbstractBuilder<T, ExtendedBuilder<T>> {
        public ExtendedBuilder() {

        }

    }


}
