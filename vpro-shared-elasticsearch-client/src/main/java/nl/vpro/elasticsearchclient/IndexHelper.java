package nl.vpro.elasticsearchclient;

import lombok.Getter;
import lombok.NonNull;
import lombok.Setter;
import lombok.SneakyThrows;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.io.*;
import java.net.ConnectException;
import java.net.URLEncoder;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.*;
import java.util.stream.Collectors;

import org.apache.commons.io.IOUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.http.HttpEntity;
import org.apache.http.entity.ContentType;
import org.apache.http.nio.entity.NByteArrayEntity;
import org.apache.http.nio.entity.NStringEntity;
import org.apache.http.util.EntityUtils;
import org.elasticsearch.client.*;
import org.jspecify.annotations.Nullable;
import org.meeuw.collections.CloseableIterator;
import org.meeuw.time.TimeUtils;
import org.slf4j.*;
import org.slf4j.event.Level;
import org.slf4j.spi.LoggingEventBuilder;

import com.google.common.base.Suppliers;

import nl.vpro.elasticsearch.*;
import nl.vpro.jackson3.Jackson3Mapper;
import nl.vpro.logging.simple.*;
import nl.vpro.util.IntegerVersion;
import nl.vpro.util.Version;

import static java.util.concurrent.TimeUnit.SECONDS;
import static nl.vpro.elasticsearch.Constants.*;
import static nl.vpro.elasticsearch.Constants.Methods.*;
import static nl.vpro.elasticsearch.ElasticSearchIndex.resourceToObjectNode;
import static nl.vpro.logging.simple.Slf4jSimpleLogger.slf4j;

/**
 * Some tools to automatically create indices and put mappings and stuff.
 * <p>
 * It is associated with one index and one cluster, and contains the methods to create/delete/update the index settings themselves.
 * <p>
 * Also, it contains utilities to perform some common get/post-operations (like indexing/deleting a node), creating bulk requests, and executing them, where the index name than can be implicit.
 *
 * @author Michiel Meeuwissen
 * @since 0.24
 */
@SuppressWarnings({"UnusedReturnValue", "unused", "resource"})
@Getter
@Setter
public class IndexHelper implements IndexHelperInterface<RestClient>, AutoCloseable {

    private static final Jackson3Mapper LENIENT = Jackson3Mapper.LENIENT;
    private final SimpleLogger log;
    private Supplier<String> indexNameSupplier;
    private Supplier<ObjectNode> settings;
    private List<String> aliases;
    private ESClientFactory clientFactory;
    private final Supplier<ObjectNode> mapping;
    private ObjectMapper objectMapper;
    private File writeJsonDir;
    private ElasticSearchIndex elasticSearchIndex;
    private boolean countAfterCreate;
    private final Supplier<Map<String, String>> mdcSupplier;
    private final Distribution distribution;

    CompletableFuture<Info> info = null;


    public static class Builder {

        public Builder log(Logger log){
            this.simpleLogger(slf4j(log));
            return this;
        }

        public Builder log(org.apache.logging.log4j.Logger log){
            this.simpleLogger(Log4j2SimpleLogger.of(log));
            return this;
        }

        public Builder mappingResource(String mapping) {
            return mapping(() -> resourceToObjectNode(mapping));
        }

        public Builder settingsResource(final String resource) {
            return settings(() -> resourceToObjectNode(resource)
            );
        }

        public Builder indexName(final String indexName) {
            return indexNameSupplier(() -> indexName);
        }
    }

    @lombok.Builder(builderClassName = "Builder")
    private IndexHelper(
        SimpleLogger simpleLogger,
        @NonNull ESClientFactory client,
        ElasticSearchIndex elasticSearchIndex,
        Supplier<String> indexNameSupplier,
        Supplier<ObjectNode> settings,
        Supplier<ObjectNode> mapping,
        File writeJsonDir,
        ObjectMapper objectMapper,
        List<String> aliases,
        boolean countAfterCreate,
        Supplier<Map<String, String>> mdcSupplier,
        @Nullable Distribution distribution
        ) {
        if (elasticSearchIndex != null) {
            if (indexNameSupplier == null) {
                indexNameSupplier = elasticSearchIndex::getIndexName;
            }
            if (settings == null) {
                settings = () -> resourceToObjectNode(elasticSearchIndex.getSettingsResource());
            }
            if (mapping == null) {
                mapping = elasticSearchIndex.mapping();
            }
            if (aliases == null || aliases.isEmpty()) {
                // no explicit aliases, use those as specified by index
                aliases = new ArrayList<>(elasticSearchIndex.getAliases());
                // also add the index name itself if that is missing, which is implicit.
                if (! aliases.contains(elasticSearchIndex.getIndexName())) {
                    aliases.add(elasticSearchIndex.getIndexName());
                }
            }
            this.elasticSearchIndex = elasticSearchIndex;
        }
        this.log = simpleLogger == null ? slf4j(LoggerFactory.getLogger(IndexHelper.class)) : simpleLogger;
        this.clientFactory = client;
        this.indexNameSupplier = indexNameSupplier == null ? () -> "" : indexNameSupplier;
        this.settings = settings;
        this.writeJsonDir = writeJsonDir;
        this.objectMapper = objectMapper == null ? Jackson3Mapper.getPublisherInstance().mapper() : objectMapper;
        this.aliases = aliases == null ? Collections.emptyList() : aliases;
        this.countAfterCreate = countAfterCreate;
        this.mdcSupplier = mdcSupplier == null ? MDC::getCopyOfContextMap : mdcSupplier;
        this.distribution = distribution;
        this.mapping = mapping;
    }

    public static IndexHelper.Builder of(Logger log, ESClientFactory client, ElasticSearchIndex index) {
        return IndexHelper.builder()
            .log(log)
            .client(client)
            .elasticSearchIndex(index)
            ;
    }

    public static IndexHelper.Builder of(org.apache.logging.log4j.Logger log, ESClientFactory client, ElasticSearchIndex index) {
        return IndexHelper.builder()
            .simpleLogger(Log4j2SimpleLogger.of(log))
            .client(client)
            .elasticSearchIndex(index)
            ;
    }

    public static IndexHelper.Builder of(String cat, ESClientFactory client, ElasticSearchIndex index) {
        return IndexHelper.builder()
            .log(LoggerFactory.getLogger(cat))
            .client(client)
            .elasticSearchIndex(index)
            ;
    }


    /**
     * {@inheritDoc}
     * <p>
     * Cached by {@link ESClientFactory#client(String, Consumer)}.
     * @see #clientAsync(Consumer)
     */
    @Override
    public RestClient client() {
        try {
            return clientAsync((c) -> {
                if (countAfterCreate) {
                    log.info("Index {}: entries: {}", getIndexName(), count(c));
                } else {
                    log.info("Index {}: {}", getIndexName(), c);
                }
            }).get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException(e);
        } catch (ExecutionException e) {
            if (e.getCause() instanceof ConnectException) {
                clientFactory.invalidate();
            }
            throw new RuntimeException(e);
        }
    }

    /**
     * Returns client after that checks on it are performed.
     */
    public Future<RestClient> clientAsync(Consumer<RestClient> callback) {
        String name = IndexHelper.class.getName();
        if (indexNameSupplier != null) {
            name += "." + indexNameSupplier.get();
        }
        if (clientFactory instanceof AsyncESClientFactory asyncESClientFactory) {
            return asyncESClientFactory.clientAsync(name, callback);
        } else {
            RestClient client = clientFactory.client(name, callback);
            return CompletableFuture.completedFuture(client);
        }
    }


    /**
     * Creates the new associated index
     * @param createIndex options for doing that
     */
    @Override
    @SneakyThrows
    public  void createIndex(CreateIndex createIndex)  {

        if (getIndexName().isEmpty()){
            throw new IllegalStateException("No index name configured");
        }
        final String supplied = indexNameSupplier.get();

        final String indexName;
        if (createIndex.isUseNumberPostfix()) {
            long number = firstNewNumber();
            indexName = supplied + "-" + number;
        } else {
            indexName = supplied;
        }

        ObjectNode request = Jackson3Mapper.INSTANCE.writer().createObjectNode();

        if (createIndex.isCreateAliases() && (! this.aliases.isEmpty() || createIndex.isUseNumberPostfix())) {
            ObjectNode aliases = request.withObject("/aliases");
            for (String alias : this.aliases) {
                if (alias.equals(indexName)) {
                    continue;
                }
                if (alias.equals(supplied)) {
                    if (aliasExists(alias)) {
                        log.info("Not making alias {} because it exists already");
                        continue;
                    }
                }
                aliases.withObject("/" + alias);
            }
        }

        ObjectNode  settings = request.set("settings", this.settings.get());
        if (createIndex.isForReindex()){
            forReindex(settings);
        }
        if (createIndex.getShards() != null) {
            ObjectNode index = settings.withObject(P_SETTINGS).withObject(P_INDEX);
            index.put("number_of_shards", createIndex.getShards());
        }
        if (createIndex.getNumberOfReplicas() != null) {
            ObjectNode index = settings.withObject(P_SETTINGS).withObject(P_INDEX);
            index.put("number_of_replicas", createIndex.getNumberOfReplicas());
        }
        if (mapping == null) {
            throw new IllegalStateException("No mappings provided in " + this);
        }
        ObjectNode mappingJson = mapping.get();
        if (elasticSearchIndex != null) {
            BiConsumer<Distribution, ObjectNode> mappingsProcessor = elasticSearchIndex.getMappingsProcessor();
            mappingsProcessor.accept(getInfo().get().getDistribution(), mappingJson);
        }
        request.set("mappings", mappingJson);
        HttpEntity entity = entity(request);

        if (log.isDebugEnabled()) {
            log.debug("Creating index {} with mapping {}: {}", indexName, mapping, request.toString());
        } else {
            log.info("Creating index {}: ", indexName, request.toString());
        }
        Request req = new Request(PUT, "/" + indexName);
        req.setEntity(entity);
        ObjectNode response = read(client().performRequest(req));


        if (response.get("acknowledged").booleanValue()) {
            String setIndexName = getIndexName();
            if (! Objects.equals(setIndexName, indexName)) {
                setIndexName(indexName);
                log.info("Created index {} (postfixed from {})", getIndexName(), setIndexName);
            } else {
                log.info("Created index {}", getIndexName());
            }
        } else {
            log.warn("Could not create index {}", indexName);
        }

    }

    public final List<String> getIndices() throws IOException {
        Request req = new Request(GET, "/_cat/indices/" + getIndexName() + "-*");

        Response response = client().performRequest(req);
        List<String> result = new ArrayList<>();
        for (String line : IOUtils.toString(response.getEntity().getContent(), Charset.defaultCharset()).split("\\n")) {
            if (StringUtils.isNotBlank(line)) {
                String[] split = line.split("\\s+");
                result.add(split[2]);
            }
        }
        return result;
    }

    public long firstNewNumber() throws IOException {
        long number = 0;
        for (String existing : getIndices()) {
            String[] split = existing.split("-", 2);
            long existingNumber = Long.parseLong(split[1]);
            if (existingNumber >= number) {
                number = existingNumber + 1;
            }
        }
        return number;
    }


    /**
     * For the current index. Reput the settings.
     * <p>
     * Before doing that remove all settings from the settings object, that may not be updated, otherwise ES gives errors.
     *
     * @param postProcessSettings You may want to modify the settings objects even further before putting it to ES.
     */
    @SafeVarargs
    @SneakyThrows
    public final void reputSettings(Consumer<ObjectNode>... postProcessSettings) {
        ObjectNode request = Jackson3Mapper.INSTANCE.writer().createObjectNode();
        ObjectNode  settings = request.set("settings", this.settings.get());
        ObjectNode index = settings.withObject(P_SETTINGS).withObject(P_INDEX);
        if (!index.has("refresh_interval")) {
            index.put("refresh_interval", "30s");
        }
        // remove stuff that cannot be updated
        index.remove("analysis");
        index.remove("number_of_shards");
        index.remove("sort.order");
        index.remove("sort.field");


        // allow to caller to modify it further
        for (Consumer<ObjectNode> consumer : postProcessSettings) {
            consumer.accept(settings);
        }
        HttpEntity entity = entity(request);
        Request req = createPut(Paths.SETTINGS);
        req.setEntity(entity);
        ObjectNode response = read(client().performRequest(req));

        log.info("settings: {}", response);
    }

    public void reputSettings(boolean forReindex) {
        reputSettings(forReindex ? IndexHelper::forReindex : on -> {});
    }


    @SafeVarargs
    @SneakyThrows
    public final void reputMappings(Consumer<ObjectNode>... consumers) {
        ObjectNode request = mapping.get();
        Distribution distribution = getInfo().get().getDistribution();
        elasticSearchIndex.getMappingsProcessor().accept(distribution, request);

        for(Consumer<ObjectNode> consumer: consumers) {
            consumer.accept(request);
        }
        HttpEntity entity = entity(request);
        Request req = createPut(Paths.MAPPING);
        req.setEntity(entity);
        ObjectNode response = read(client().performRequest(req));

        log.info("mappings: {}", response);
    }

    /**
     * Update  the settings json so that is proper for 'reindexing'
     *
     * @see <a href="https://www.elastic.co/guide/en/elasticsearch/reference/current/reindex-upgrade-remote.html">reindex</a>
     */
    public static void forReindex(ObjectNode  settings) {
        //https://www.elastic.co/guide/en/elasticsearch/reference/current/reindex-upgrade-remote.html
        ObjectNode index = settings.withObject(P_SETTINGS).withObject(P_INDEX);
        index.put("refresh_interval", -1);
        index.put("number_of_replicas", 0);
    }


    /**
     * Checks whether the associated index exists
     */
    @Override
    public boolean checkIndex() {
        try {
            Response response = client().performRequest(createHead(null));
            boolean result =  response.getStatusLine().getStatusCode() != 404;
            EntityUtils.consumeQuietly(response.getEntity());
            return result;
        } catch (IOException e) {
            log.error(e.getMessage(), e);
            return false;
        }
    }


    public void deleteIndex()  {
        try {
            Response delete = client().performRequest(createDelete(null));

            log.info("{}", delete);
            EntityUtils.consumeQuietly(delete.getEntity());
        } catch (IOException e) {
            log.error(e.getMessage(), e);
        }
    }

    public long clearIndex() {
        final List<BulkRequestEntry> bulk = new ArrayList<>();
        try (ElasticSearchIterator<JsonNode> i = ElasticSearchIterator.of(client())) {
            i.prepareSearch(getIndexName());

            while (i.hasNext()) {
                JsonNode node = i.next();
                if (node.has(Fields.ROUTING)) {
                    bulk.add(deleteRequestWithRouting(node.get(Fields.ID).asString(), node.get(Fields.ROUTING).asString()));
                } else {
                    bulk.add(deleteRequest(node.get(Fields.ID).asString()));
                }
            }
        }
        if (!bulk.isEmpty()) {
            ObjectNode bulkResult = bulk(bulk);
            bulkLogger(LoggerFactory.getLogger(log.getName())).accept(bulkResult);
        }
        return bulk.size();
    }


    /**
     * Issue a 'refresh' command, so we can be sure that index operations are handled.
     * Must be used in test cases.
     */
    public boolean refresh() {

        try {

            Request refresh = new Request(POST, "/_all/_refresh"); // not using var: lombok 1.18.48 + javac 27 crash (JDK-8268850)
            Response response = client().performRequest(refresh);
            JsonNode read = read(response);

            if (read == null) {
                return false;
            }
            log.info("refresh response {}", read);

            return read.get("_shards").get("failed").intValue() == 0;
        } catch (IOException e) {
            log.error(e.getMessage(), e);
            return false;
        }
    }

    /**
     * Obtains version of connected elasticsearch deployment
     */
    public String getVersionNumber() {

        try {
            Response response = client().performRequest(new Request(GET, "/"));
            JsonNode read = read(response);
            return read.get("version").get("number").asString();
        } catch (IOException e) {
            log.error(e.getMessage(), e);
            return null;
        }
    }

    /**
     * Obtains version of connected elasticsearch deployment as a {@link nl.vpro.util.IntegerVersion}
     */
    public Version<Integer> getVersion() {
        return Version.parseIntegers(getVersionNumber());
    }

    private Supplier<Map<String, String>> unaliasing;

    public String unalias(String alias) {
        if (unaliasing == null) {
            if (clientFactory == null) {
                log.warn("No client factory, can't implicitly unalias");
                unaliasing = HashMap::new;
            } else {
                unaliasing = Suppliers.memoizeWithExpiration(() -> {
                    Map<String, String> result = new HashMap<>();
                    try {
                        Request request = new Request(GET, "/_cat/aliases");
                        request.setOptions(request.getOptions().toBuilder().addHeader("accept", "application/json"));

                        Response response = client().performRequest(request);
                        ArrayNode read = readArray(response);
                        for (JsonNode i : read) {
                            result.put(i.get("alias").stringValue(), i.get(INDEX).stringValue());
                        }
                    } catch (IOException e) {
                        log.error(e.getMessage(), e);

                    }
                    return result;
                }, 10, TimeUnit.MINUTES);
            }
        }
        return unaliasing.get().getOrDefault(alias, alias);
    }

    public boolean aliasExists(String alias) throws IOException {
        Request request = new Request(HEAD, "/_alias/" + alias);
        Response response = client().performRequest(request);
        return response.getStatusLine().getStatusCode() == 200;
    }

    public ObjectNode search(ObjectNode request) {
        String indexName = indexNameSupplier == null ? null : indexNameSupplier.get();
        return post((indexName == null ? "" : indexName) + Paths.SEARCH, request);
    }

    public ObjectNode deleteByQuery(ObjectNode request) {
        return post(getIndexName() + Paths.DELETE_BY_QUERY, request);
    }

    public ObjectNode updateByQuery(ObjectNode request) {
        return post(getIndexName() + Paths.UPDATE_BY_QUERY, request);
    }


    @SafeVarargs
    public final Future<ObjectNode> searchAsync(ObjectNode request, Consumer<ObjectNode>... listeners) {
        String indexName = indexNameSupplier == null ? null : indexNameSupplier.get();
        return postAsync((indexName == null ? "" : indexName) + Paths.SEARCH, request, listeners);
    }


    @SafeVarargs
    public final ObjectNode post(String path, ObjectNode request, Consumer<Request>... consumers) {
        return postEntity(path, entity(request), consumers);
    }

    @SafeVarargs
    public final ObjectNode put(String path, ObjectNode request, Consumer<Request>... consumers) {
        return putEntity(path, entity(request), consumers);
    }

    @SafeVarargs
    public final ObjectNode postEntity(String path, HttpEntity entity, Consumer<Request>... consumers)
    {
        return sendEntity(POST, path, entity, consumers);
    }

     @SafeVarargs
     public final ObjectNode putEntity(String path, HttpEntity entity, Consumer<Request>... consumers)
    {
        return sendEntity(PUT, path, entity, consumers);
    }

    @SafeVarargs
    public final ObjectNode sendEntity(String method, String path, HttpEntity entity, Consumer<Request>... consumers) {
        try {

            Request req = new Request(method, path);
            req.setEntity(entity);
            for (Consumer<Request> c : consumers) {
                c.accept(req);
            }
            log.debug("Posting to {}", path);

            Response response = client().performRequest(req);

            return read(response);
        } catch (IOException e) {
            log.error(e.getMessage(), e);
            throw new RuntimeException(e);
        }
    }

    public static HttpEntity entity(JsonNode node) {
        return new NStringEntity(saveToString(node), ContentType.APPLICATION_JSON);
    }

    public static HttpEntity entity(byte[] json) {
        return new NByteArrayEntity(json, ContentType.APPLICATION_JSON);
    }

    /**
     * @param path path to post to
     * @param request json to post to that.
     * @param listeners Listeners to process results (e.g. log errors or indexing)
     */
    @SafeVarargs
    public final CompletableFuture<ObjectNode> postAsync(@NonNull String path, @NonNull ObjectNode request, @NonNull Consumer<ObjectNode>... listeners) {
        final CompletableFuture<ObjectNode> future = new CompletableFuture<>();
        clientAsync((client) -> {
            log.debug("posting");
            Request req = new Request(POST, path);
            req.setEntity(entity(request));
            client.performRequestAsync(req, listen(log, request.toString(), future, listeners));
            }
        );
        return future;
    }

    public static Optional<BulkRequestEntry> find(
        @NonNull final Collection<BulkRequestEntry> jobs,
        @NonNull final ObjectNode responseItem) {
        return jobs.stream().filter(
            item -> BulkRequestEntry
                .idFromActionNode(responseItem)
                .equals(item.getId())
        ).findFirst();
    }

    @SafeVarargs
    static protected ResponseListener listen(
        SimpleLogger log,
        @NonNull final String requestDescription,
        @NonNull final CompletableFuture<ObjectNode> future,
        @NonNull Consumer<ObjectNode>... listeners) {
        return new ResponseListener() {
            @Override
            public void onSuccess(Response response) {
                ObjectNode result = read(log, response);
                future.complete(result);
                for (Consumer<ObjectNode> rl : listeners) {
                    rl.accept(result);
                }
            }

            @Override
            public void onFailure(Exception exception) {
                if (exception instanceof ResponseException re) {
                    future.completeExceptionally(exception);
                    Response response = re.getResponse();
                    try {
                        ObjectNode result = read(log, response);
                        if (result == null) {
                            log.warn("{} No object node found from {}", requestDescription, response);
                            result = Jackson3Mapper.INSTANCE.writer().createObjectNode();
                        }
                        for (Consumer<ObjectNode> rl : listeners) {
                            rl.accept(result);
                        }
                    } finally {
                        EntityUtils.consumeQuietly(response.getEntity());
                    }
                } else {
                    log.error("{}: {}", requestDescription, exception.getMessage(), exception);
                    future.completeExceptionally(exception);
                    ObjectNode error  = Jackson3Mapper.LENIENT.writer().createObjectNode();
                    error.put("errors", true);
                    error.putArray("items");
                    error.put("message", exception.getMessage());
                    for (Consumer<ObjectNode> rl : listeners) {
                        rl.accept(error);
                    }
                }
            }
        };
    }

    public ObjectNode index(String id, Object o) {
        return index(id, o, (node) -> {});
    }

    public ObjectNode index(String id, byte[] o) {
        HttpEntity entity = entity(o);
        return postEntity(indexPath(id), entity);
    }

    public ObjectNode index(String id, Object o, Consumer<ObjectNode> sourceConsumer) {
        ObjectNode jsonNode = objectMapper.valueToTree(o);
        sourceConsumer.accept(jsonNode);
        return put(indexPath(id), jsonNode);
    }


    /**
     */
    public ObjectNode indexWithRouting(String id, byte[] o, String routing) {
        return putEntity(indexPath(id), entity(o), req -> req.addParameter(ROUTING, routing));
    }

    /**
     */
    public ObjectNode indexWithRouting(String id, Object o, String routing) {
        return indexWithRouting(id, o, routing, (node) -> {});
    }
    /**
     */
    public ObjectNode indexWithRouting(String id, Object o, String routing, Consumer<ObjectNode> sourceConsumer) {
        ObjectNode jsonNode = objectMapper.valueToTree(o);
        sourceConsumer.accept(jsonNode);
        return post(indexPath(id), jsonNode, req -> req.addParameter(ROUTING, routing));
    }

    public ObjectNode index(BulkRequestEntry indexRequest) {
        return post(
            _indexPath(
                indexRequest.getAction().get(TYPE).stringValue(),
                indexRequest.getAction().get(ID).stringValue(),
                indexRequest.getAction().get(PARENT).stringValue()
            ),
            indexRequest.getSource()
        );
    }


    protected String indexPath(String id) {
        return _indexPath(DOC, id, null);
    }

    protected String _indexPath(String type, @Nullable String id, @Nullable String parent) {
        String path = '/' + getIndexName() + "/" + type + (id == null ? "" : ("/" + encode(id)));
        if (parent != null) {
            path += "?parent=" + parent;
        }
        return path;
    }


    public ObjectNode delete(String id) {
        try {
            client().performRequest(createDelete("/" + DOC + "/" + encode(id)));
        } catch (IOException e) {
            log.error(e.getMessage(), e);
        }
        return null;
    }


    @SafeVarargs
    public final Future<ObjectNode> deleteAsync(
        @NonNull BulkRequestEntry deleteRequest,
        @NonNull Consumer<ObjectNode>... listeners) {
        return deleteAsync(deleteRequest.getAction().get(TYPE).stringValue(), deleteRequest.getSource().get(ID).stringValue(), listeners);
    }


    @SafeVarargs
    private CompletableFuture<ObjectNode> deleteAsync(String type, @NonNull String id, @NonNull Consumer<ObjectNode>... listeners) {
        final CompletableFuture<ObjectNode> future = new CompletableFuture<>();

        client().performRequestAsync(createDelete( "/" + type + "/" + encode(id)),
            listen(log, "delete " + type + "/" + id, future, listeners)
        );
        return future;
    }

    public  Optional<JsonNode> get(String id){
        return _get(id, null);
    }

    public  List<@NonNull Optional<JsonNode>> mget(String... ids){
        return mget(Arrays.asList(ids));
    }

    public  List<@NonNull Optional<JsonNode>> mgetWithRouting(RoutedId... ids){
        return mgetWithRouting(Arrays.asList(ids));
    }

    public  List<@NonNull Optional<JsonNode>> mget(Collection<String> ids) {
        return mgetWithRouting(ids.stream().map(i -> new RoutedId(i, null)).collect(Collectors.toList()));
    }

    public  List<@NonNull Optional<JsonNode>> mgetWithRouting(Collection<RoutedId> ids){
        if (ids.isEmpty()) {
            return Collections.emptyList();
        }
        Request get = createGet("/_mget");
        //get.addParameter("routing", "AUTO_WEKKERWAKKER");

        ObjectNode body = Jackson3Mapper.INSTANCE.writer().createObjectNode();
        ArrayNode array = body.withArray("docs");
        for (RoutedId id :ids ) {
            ObjectNode doc = array.addObject();
            doc.put(Fields.ID, id.id);
            if (id.routing != null) {
                doc.put(ROUTING, id.routing);
            }
        }

        get.setJsonEntity(saveToString(body));
        List<Optional<JsonNode>> result = new ArrayList<>();
        try {
            Response response = client().performRequest(get);
            ObjectNode objectNode = read(response);
            ArrayNode docs = objectNode.withArray("docs");

            for (JsonNode n : docs) {
                boolean found = n.has("found") && n.get("found").asBoolean();
                if (found) {
                    result.add(Optional.of(n));
                } else {
                    result.add(Optional.empty());
                }
            }

            return result;
        } catch (IOException e) {
            log.error(e.getMessage(), e);
        }
        return result;
    }

    public  Optional<JsonNode> getWithRouting(String id, String routing){
        return _get(id, routing);
    }

    public  Optional<JsonNode> getWithRouting(RoutedId id){
        return _get(id.id, id.routing);
    }


    protected Optional<JsonNode> _get(String id, String routing) {
        try {
            Request get = createGet("/" + DOC + "/" + encode(id));
            if (routing != null){
                get.addParameter("routing", routing);
            }
            Response response = client()
                .performRequest(get);

            return Optional.of(read(response));
        } catch (ResponseException re) {
            if (re.getResponse().getStatusLine().getStatusCode() == 404) {
                return Optional.empty();
            }
            if (re.getResponse().getStatusLine().getStatusCode() >= 400) {
                log.error(re.getMessage(), re);
            } else {
                log.debug(re.getMessage());
            }
            return Optional.empty();
        } catch (IOException e) {
            log.error(e.getMessage(), e);
            throw new RuntimeException(e);
        }
    }




    private <T> Optional<T> _get(Collection<String> type, String id, Function<JsonNode, T> adapter) {
        ObjectNode body = Jackson3Mapper.INSTANCE.writer().createObjectNode();
        ArrayNode array = body.withArray("docs");
        for (String t : type) {
            ObjectNode doc = array.addObject();
            doc.put(Fields.ID, id);
            doc.put(Fields.TYPE, t);
        }
        ObjectNode post = post(getIndexName() + "/_mget", body);

        ArrayNode result = post.withArray("docs");
        for (JsonNode n : result) {
            if (n.get("found").booleanValue()) {
                return Optional.of(adapter.apply(n));
            }
        }
        return Optional.empty();
    }

    public <T> Optional<T> get(String id, Function<JsonNode, T> adapter) {
        return get(id).map(adapter);
    }


    public Optional<JsonNode> getSource(String id) {
        return get(id).map(jn -> jn.get(Fields.SOURCE));
    }


    /**
     * Reads a response to json, logging to {@link #log}
     */
    public  ObjectNode read(Response response) {
        return read(log, response);
    }

    /**
     * Reads a response to json, logging to {@link #log}
     */
    public  ArrayNode readArray(Response response) {
        return read(log, response, ArrayNode.class);
    }

    /**
     * Reads a response to json, using {@link Jackson3Mapper#getLenientInstance()}, catch exceptions,
     * make sure resources are closed.
     */
    public static <T extends JsonNode> T read(SimpleLogger log, Response response, Class<T> clazz) {
        try {
            HttpEntity entity = response.getEntity();
            try (InputStream inputStream = entity.getContent()) {
                return LENIENT
                    .readerFor(clazz)
                    .readValue(inputStream);
            } finally {
                EntityUtils.consumeQuietly(entity);
            }

        } catch (IOException | JacksonException e) {
            log.error(e.getMessage(), e);
            return null;
        }
    }

    public static ObjectNode read(SimpleLogger log, Response response) {
        if (response.getHeader("content-type").startsWith(ContentType.APPLICATION_JSON.getMimeType())) {
            return read(log, response, ObjectNode.class);
        } else {
            ObjectNode n = Jackson3Mapper.INSTANCE.writer().createObjectNode();
            try {
                n.put("error", true);
                n.put("body", IOUtils.toString(response.getEntity().getContent(), StandardCharsets.UTF_8));
                n.put("statusCode", response.getStatusLine().getStatusCode());
                n.put("statusLine", response.getStatusLine().toString());
                n.put("requestLine", response.getRequestLine().toString());
            } catch (IOException e) {
                log.error(e.getMessage(), e);
            }
            return n;
        }
    }

    String encode(@NonNull String id) {
        return URLEncoder.encode(id, StandardCharsets.UTF_8);
    }

    /**
     * Creates a {@link BulkRequestEntry} for indexing an object with given id.
     * @param id The id of the object to use
     * @param o The object to index
     * @param consumers consumer a list of {@link ObjectNode} {@link Consumer}s that will be called on the source node after that is constructed from the object to index
     */
    @SafeVarargs
    public final BulkRequestEntry indexRequest(String id, Object o, Consumer<ObjectNode>... consumers) {
        ObjectNode actionLine = objectMapper.createObjectNode();
        ObjectNode index = actionLine.withObject(P_INDEX);
        index.put(Fields.ID, id);
        index.put(Fields.INDEX, getIndexName());

        ObjectNode objectNode  = objectMapper.valueToTree(o);
        return BulkRequestEntry.builder()
            .action(actionLine)
            .source(objectNode)
            .unalias(this::unalias)
            .mdc(mdcSupplier.get())
            .sourceConsumer((on) -> {
                for (Consumer<ObjectNode> c : consumers) {
                    c.accept(on);
                }
            }).build();

    }
    /**
     * Creates a {@link BulkRequestEntry} for indexing an object with given id.
     * @param id The id of the object to use
     * @param o The object to index
     * @param consumers a list of {@link ObjectNode} {@link Consumer}s that will be called on the the source node after that is constructed from the object to index
     */
    @SafeVarargs
    public final BulkRequestEntry updateRequest(String id, Object o, Consumer<ObjectNode>... consumers) {
        ObjectNode actionLine = objectMapper.createObjectNode();
        ObjectNode update = actionLine.withObject(P_UPDATE);
        update.put(Fields.ID, id);
        update.put(Fields.INDEX, getIndexName());
        update.put(RETRY_ON_CONFLICT, 3);
        ObjectNode updateNode  = objectMapper.createObjectNode();
        ObjectNode objectNode = objectMapper.valueToTree(o);

        updateNode.set(Fields.DOC, objectNode);
        updateNode.put(Fields.DOC_AS_UPSERT, false);
        return BulkRequestEntry.builder()
            .action(actionLine)
            .source(updateNode)
            .unalias(this::unalias)
            .mdc(mdcSupplier.get())
            .sourceConsumer((on) -> {
                for (Consumer<ObjectNode> c : consumers) {
                    ObjectNode doc = (ObjectNode) on.get(Fields.DOC);
                    c.accept(doc);
                }}
            ).build();

    }

    /**
     * Creates a {@link BulkRequestEntry} for indexing an object with given id, and routing
     * @param id The id of the object to use
     * @param o The object to index
     * @param routing The routing to use
     * @param consumers consumer a list of {@link ObjectNode} {@link Consumer}s that will be called on the the source node after that is constructed from the object to index
     */
    @SafeVarargs
    public final BulkRequestEntry indexRequestWithRouting(String id, Object o, String routing, Consumer<ObjectNode>... consumers) {
        BulkRequestEntry request =
            indexRequest(id, o, consumers);
        request.getAction()
            .withObject(P_INDEX)
            .put(ROUTING, routing);
        return request;
    }


    public BulkRequestEntry deleteRequest(String id) {
        ObjectNode actionLine = Jackson3Mapper.INSTANCE.writer().createObjectNode();
        ObjectNode index = actionLine.withObject(P_DELETE);
        index.put(Fields.ID, id);
        index.put(Fields.INDEX, getIndexName());
        return new BulkRequestEntry(actionLine, null, this::unalias, mdcSupplier.get());
    }

    public BulkRequestEntry deleteRequestWithRouting(String id, String routing) {
        BulkRequestEntry request  = deleteRequest(id);
        request.getAction().withObject(P_DELETE)
            .put(ROUTING, routing);
        return request;
    }

    public ObjectNode bulk(Collection<BulkRequestEntry> request) {
        if (request.isEmpty()) {
            return objectMapper.createObjectNode();
        } else {
            try {
                Request req = new Request(POST, Paths.BULK);
                req.setEntity(bulkEntity(request));

                writeJson(log, writeJsonDir, request);
                return  read(
                    client().performRequest(req)
                );
            } catch (IOException e) {
                log.error(e.getMessage(), e);
                return null;
            }
        }
    }


    @SafeVarargs
    public final CompletableFuture<ObjectNode> bulkAsync(
        Collection<BulkRequestEntry> request, Consumer<ObjectNode>... listeners) {
        return bulkAsync(log, writeJsonDir, client(), request, listeners);
    }

    /**
     * @param parameters Request parameters for the bulk request (e.g. {@code refresh=wait_for})
     * @since 5.20
     */
    @SafeVarargs
    public final CompletableFuture<ObjectNode> bulkAsync(
        Collection<BulkRequestEntry> request,
        Map<String, String> parameters,
        Consumer<ObjectNode>... listeners) {
        return bulkAsync(log, writeJsonDir, client(), request, parameters, listeners);
    }


    /**
     *
     * @param request Collection of {@link BulkRequestEntry}s
     * @param listeners Listeners to process results (e.g. log errors or indexing)
     */
    @SafeVarargs
    public static CompletableFuture<ObjectNode> bulkAsync(
        SimpleLogger log,
        File jsonDir,
        RestClient client,
        Collection<BulkRequestEntry> request,
        Consumer<ObjectNode>... listeners) {
        return bulkAsync(log, jsonDir, client, request, Map.of(), listeners);
    }

    /**
     *
     * @param request Collection of {@link BulkRequestEntry}s
     * @param parameters Request parameters for the bulk request. E.g. {@code refresh=wait_for}, to make the request only return when the changes are visible for search.
     * @param listeners Listeners to process results (e.g. log errors or indexing)
     * @since 5.20
     */
    @SafeVarargs
    public static CompletableFuture<ObjectNode> bulkAsync(
        SimpleLogger log,
        File jsonDir,
        RestClient client,
        Collection<BulkRequestEntry> request,
        Map<String, String> parameters,
        Consumer<ObjectNode>... listeners) {
        final CompletableFuture<ObjectNode> future = new CompletableFuture<>();
        if (request.isEmpty()) {
            return CompletableFuture.completedFuture(null);
        }

        Request req = new Request(POST, Paths.BULK);
        parameters.forEach(req::addParameter);
        req.setEntity(bulkEntity(request));
        writeJson(log, jsonDir, request);

        client.performRequestAsync(req,
            listen(log, request.size() + " bulk operations", future, listeners)
        );
        return future;
    }

    protected static HttpEntity bulkEntity(Collection<BulkRequestEntry> request) {
        StringBuilder builder = new StringBuilder();
        for (BulkRequestEntry n : request) {
            builder.append(n.getAction());
            builder.append("\n");
            n.use();
            if (n.getSource() != null) {
                builder.append(saveToString(n.getSource()));
                builder.append("\n");
            }
        }
        return new NStringEntity(builder.toString(), ContentType.APPLICATION_JSON);
    }

    static protected String saveToString(JsonNode jsonNode) {
        String value = jsonNode.toString();
        return value.replaceAll("\\p{Cc}", "");
    }

    @SneakyThrows
    static protected byte[]  saveToArray(JsonNode jsonNode)  {
        return LENIENT.writer().writeValueAsBytes(jsonNode);
    }

    @Override
    @SneakyThrows
    public long count() {
        return count(client());
    }

    @SneakyThrows
    protected long count(RestClient client) {
        Request get = createGet(Paths.COUNT);
        return parseCount(client.performRequest(get));
    }


    public void countAsync(final Consumer<Long> consumer) {
        Request get = createGet(Paths.COUNT);
        clientAsync(c -> c.performRequestAsync(get, new ResponseListener() {
            @Override
            public void onSuccess(Response response) {
                long count = parseCount(response);
                consumer.accept(count);
            }

            @Override
            public void onFailure(Exception e) {
                log.warn("For count on {}", this, e);
            }
        }));
    }

    protected long parseCount(Response response) {
        JsonNode result = read(response);
        return result.get("count").longValue();
    }

    public  Optional<JsonNode> getActualSettings() throws IOException {
        Request get = createGet(Paths.SETTINGS);
        Response response = client()
            .performRequest(get);
        if (response.getStatusLine().getStatusCode() == 200) {
            JsonNode result = read(response);
            return Optional.of(result.properties().iterator().next().getValue().get("settings").get(INDEX));
        } else {
            log.warn("For {} -> {}", get, response);
            return Optional.empty();
        }
    }

    @SneakyThrows
    public Duration getRefreshInterval()  {
        return getActualSettings().map(IndexHelper::getRefreshInterval).orElse(Duration.ofSeconds(30));
    }

    public static Duration getRefreshInterval(JsonNode settings)  {
        return getRefreshInterval(settings, Duration.ofSeconds(30));
    }

    public static Duration getRefreshInterval(JsonNode settings, Duration defaultValue)  {
        if (settings == null) {
            return defaultValue;
        }

        JsonNode jsonNode = settings.get("refresh_interval");
        if (jsonNode == null) {
            return defaultValue;
        }
        Duration result = TimeUtils.parseDuration(jsonNode.stringValue()).orElse(defaultValue);

        if (result.isNegative()) {
            return TimeUtils.MAX_DURATION;
        }
        return result;
    }

    public void setIndexName(String indexName) {
        this.indexNameSupplier = () -> indexName;
    }


    public String getIndexName() {
        return indexNameSupplier.get();
    }

    public String getClusterName() {
        try {
            return getClusterNameAsync().get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException(e);
        } catch (ExecutionException e) {
            throw new RuntimeException(e);
        }
    }


    public final CompletableFuture<String> getClusterNameAsync() {
        return getInfo().thenApply(Info::getClusterName);
    }

    @SafeVarargs
    public static CompletableFuture<String> getClusterName(SimpleLogger log, RestClient client, final Consumer<String>... callBacks) {
        return getInfo(log, client).thenApply(Info::getClusterName);
    }

    public CompletableFuture<Info> getInfo() {
        if (info == null) {
            info = getInfo(log, client()).thenApply(
                i -> {
                    if (IndexHelper.this.distribution != null && i.getDistribution() != IndexHelper.this.distribution) {
                        log.warn("Determined distribution {} is not equal equal to explicitly configured one {} (Taking the explicit one)", i.getDistribution(), this.distribution);
                        return i.withDistribution(this.distribution);
                    }
                    return i;
                }
            );

        }
        return info;
    }

    public static synchronized CompletableFuture<Info> getInfo(SimpleLogger log, RestClient client) {
        final CompletableFuture<Info> future = new CompletableFuture<>();
        client.performRequestAsync(new Request(GET, "/"), new ResponseListener() {
            @Override
            public void onSuccess(Response response) {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                try (InputStream inputStream = response.getEntity().getContent()) {
                    ObjectNode jsonNode = (ObjectNode) LENIENT.reader().readTree(inputStream);
                    String clusterName = jsonNode.get("cluster_name").stringValue();
                    String name = jsonNode.get("name").stringValue();
                    JsonNode version = jsonNode.withObject("/version");
                    String buildFlavor = version.has("build_flavor") ? version.get("build_flavor").stringValue() : "default";
                    Distribution distribution = version.has("distribution") ? Distribution.valueOf(version.get("distribution").stringValue().toUpperCase()): "default".equals(buildFlavor) ? Distribution.ELASTICSEARCH : Distribution.OPENSEARCH;
                    Info info = Info.builder()
                        .clusterName(clusterName)
                        .name(name)
                        .distribution(distribution)
                        .buildFlavor(buildFlavor)
                        .version(version.has("number") ? IntegerVersion.parseIntegers(version.get("number").stringValue()) :  null)
                        .luceneVersion(version.has("lucene_version") ? IntegerVersion.parseIntegers(version.get("lucene_version").stringValue()) :  null)
                        .build();
                    log.info("Connected with {} -> {}", jsonNode, info);
                    future.complete(info);
                } catch (IOException e) {
                    log.error(e.getMessage(), e);
                    future.completeExceptionally(e);
                }
            }

            @Override
            public void onFailure(Exception exception) {
                if (exception instanceof ConnectException) {
                    log.info(exception.getMessage());
                } else {
                    log.error("Error getting info from {}: {}", client, exception.getMessage(), exception);
                }
                future.completeExceptionally(exception);
            }

        });
        return future;
    }

    public Consumer<ObjectNode> indexLogger() {
        return indexLogger(log, () -> "");
    }

    public Consumer<ObjectNode> indexLogger(Logger logger) {
        return indexLogger(logger, () -> "");
    }

    public Consumer<ObjectNode> indexLogger(Logger logger, Supplier<String> prefix) {
        return indexLogger(Slf4jSimpleLogger.of(logger), prefix);
    }

    public Consumer<ObjectNode> indexLogger(SimpleLogger logger, Supplier<String> prefix) {
        return jsonNode -> {
            String index = jsonNode.get(Fields.INDEX).stringValue();
            String type = jsonNode.get(Fields.TYPE).stringValue();
            String id = jsonNode.get(Fields.ID).stringValue();
            Integer version = jsonNode.hasNonNull(Fields.VERSION) ? jsonNode.get(Fields.VERSION).intValue() : null;
            if (jsonNode.hasNonNull(Fields.ERROR)) {
                logger.error("{}{}/{}/{}/{}: {}", prefix.get(), clientFactory.logString(), index, type, encode(id), jsonNode);
            } else {
                if (logger.isInfoEnabled()) {
                    logger.info("{}{}/{}/{}/{} version: {}", prefix.get(), clientFactory.logString(), index, type, encode(id), version);
                }
                logger.debug("{}{}", prefix.get(), jsonNode);
            }
        };
    }

    public Consumer<ObjectNode> deleteLogger(@NonNull Logger logger) {
        return deleteLogger(logger, () -> "");
    }

    public Consumer<ObjectNode> deleteLogger(@NonNull Logger logger, @NonNull Supplier<String> prefix) {
        return deleteLogger(slf4j(logger), prefix);
    }

    public Consumer<ObjectNode> deleteLogger(@NonNull SimpleLogger logger, @NonNull Supplier<String> prefix) {
        return jsonNode -> {
            boolean found = jsonNode.has("found") && jsonNode.get("found").booleanValue();
            String index = jsonNode.get(Fields.INDEX).stringValue();
            String type = jsonNode.get(Fields.TYPE).stringValue();
            String id = jsonNode.get(Fields.ID).stringValue();
            if (logger.isInfoEnabled()) {
                if (found) {
                    int version = jsonNode.has(Fields.VERSION) ? jsonNode.get(Fields.VERSION).intValue() : -1;

                    logger.info("{}{}/{}/{}/{} version: {}", prefix.get(), clientFactory.logString(), index, type, encode(id), version);

                } else {
                    logger.info("{}{}/{}/{}/{} (not found)", prefix.get(), clientFactory.logString(), index, type, encode(id));
                }
            }
            if (logger.isDebugEnabled()) {
                logger.debug("{}{} {}", prefix.get(), clientFactory.logString(), jsonNode);
            }
        };
    }


    public Consumer<ObjectNode> bulkLogger() {
        return bulkLogger(log, log, log);
    }

    public Consumer<ObjectNode> bulkLogger(
        @NonNull Logger indexLog,
        @NonNull Logger deleteLog,
        @NonNull Logger updateLog) {
        return bulkLogger(slf4j(indexLog), slf4j(deleteLog), slf4j(updateLog));
    }


    public Consumer<ObjectNode> bulkLogger(
        @NonNull SimpleLogger indexLog,
        @NonNull SimpleLogger deleteLog,
        @NonNull SimpleLogger updateLog) {
        final StringBuilder logPrefix = new StringBuilder();
        final Consumer<ObjectNode> indexLogger = indexLogger(indexLog, logPrefix::toString);
        final Consumer<ObjectNode> deleteLogger = deleteLogger(deleteLog, logPrefix::toString);
        final Consumer<ObjectNode> updateLogger = indexLogger(updateLog, logPrefix::toString);

        return consumeBulkResult((i, total) -> {
                logPrefix.setLength(0);
                logPrefix.append(i).append('/').append(total).append(' ');
            },
            deleteLogger,
            indexLogger,
            updateLogger,
            n -> log.warn("{}Unrecognized bulk response {}", logPrefix, n)
        );
    }

    public static Consumer<ObjectNode> consumeBulkResult(
            ObjIntConsumer<Integer> each,
            Consumer<ObjectNode> deletes,
            Consumer<ObjectNode> indexes,
            Consumer<ObjectNode> updates,
            Consumer<JsonNode> unrecognized) {
        return jsonNode -> {
            final ArrayNode items = jsonNode.withArray("items");
            int i = 0;
            int total = items.size();
            for (JsonNode n : items) {
                each.accept(++i, total);
                ObjectNode on = (ObjectNode) n;
                boolean recognized = false;
                if (on.has(DELETE)) {
                    deletes.accept(on.withObject(P_DELETE));
                    recognized = true;
                }
                if (n.has(INDEX)) {
                    indexes.accept(on.withObject(P_INDEX));
                    recognized = true;
                }
                if (n.has(UPDATE)) {
                    updates.accept(on.withObject(P_UPDATE));
                    recognized = true;
                }
                if (! recognized) {
                    unrecognized.accept(n);
                }
            }
        };

    }

    public Consumer<ObjectNode> bulkLogger(@NonNull Logger logger) {
        return bulkLogger(logger, () -> Level.INFO, () ->  Level.INFO);
    }

    public Consumer<ObjectNode> bulkLogger(@NonNull Logger logger, @NonNull Supplier<Level> singleLevel, @NonNull Supplier<Level> combinedLevel) {
        return bulkLogger(logger, singleLevel, combinedLevel, true);
    }

    public Consumer<ObjectNode> bulkLogger(
        @NonNull Logger logger,
        @NonNull Supplier<Level> singleLevel,
        @NonNull Supplier<Level> combinedLevel,
        boolean singleVerbose) {
        return jsonNode -> {
            final ArrayNode items = jsonNode.withArray("items");
            String index = null;
            final List<String> deleted = new ArrayList<>();
            final List<String> indexed = new ArrayList<>();
            for (JsonNode n : items) {
                ObjectNode on = (ObjectNode) n;
                if (singleVerbose) {
                    logger.atLevel(singleLevel.get()).log("{}", on);
                }
                if (on.has(DELETE)) {
                    final ObjectNode delete = on.withObject(P_DELETE);
                    index = delete.get(Fields.INDEX).stringValue();
                    String type = delete.has(Fields.TYPE) ? delete.get(Fields.TYPE).stringValue() : DOC;
                    String id = delete.get(Fields.ID).stringValue();
                    String logEntry = handleResponse(delete, type, id);
                    deleted.add(logEntry);
                    if (! singleVerbose) {
                        logger.atLevel( singleLevel.get()).log("delete:{}", logEntry);
                    }
                    continue;
                }
                if (n.has(INDEX)) {
                    ObjectNode indexResponse = on.withObject(P_INDEX);
                    index = indexResponse.get(Fields.INDEX).stringValue();
                    String type = indexResponse.get(Fields.TYPE).stringValue();
                    String id = indexResponse.get(Fields.ID).stringValue();
                    String logEntry = handleResponse(indexResponse, type, id);
                    indexed.add(logEntry);
                    if (! singleVerbose) {
                        logger.atLevel(singleLevel.get()).log("indexed:{}", logEntry);
                    }
                    continue;
                }
                if (n.has(UPDATE)) {
                    ObjectNode indexResponse = on.withObject(P_UPDATE);
                    index = indexResponse.get(Fields.INDEX).stringValue();
                    String type = indexResponse.get(Fields.TYPE).stringValue();
                    String id = indexResponse.get(Fields.ID).stringValue();
                    String logEntry = handleResponse(indexResponse, type, id);
                    indexed.add(logEntry);
                    if (! singleVerbose) {
                        logger.atLevel( singleLevel.get()).log("updated:{}", logEntry);
                    }
                    continue;
                }
                logger.warn("Unrecognized bulk response {}", n);

            }


            if (logger.isEnabledForLevel(combinedLevel.get())) {
                LoggingEventBuilder combinedLogger = logger.atLevel(combinedLevel.get());
                if (!indexed.isEmpty()) {
                    if (!deleted.isEmpty()) {
                        combinedLogger.log("{} {} indexed: {}, revoked: {}", clientFactory.logString(), index, indexed, deleted);
                    } else {
                        combinedLogger.log("{} {} indexed: {}", clientFactory.logString(), index, indexed);
                    }
                } else if (!deleted.isEmpty()) {
                    combinedLogger.log( "{} {} revoked: {}", clientFactory.logString(), index, deleted);
                } else {
                    combinedLogger.log( "{} {} bulk request didn't yield result", clientFactory.logString(), index);
                }
            }
        };
    }

    static  String handleResponse(
        @NonNull JsonNode indexResponse,
        @NonNull String type,
        @NonNull String id) {
        int status = -1;
        if (indexResponse.has("status")) {
            status = indexResponse.get("status").intValue();
        }
        StringBuilder logEntry = new StringBuilder();
        if (status != 200) {
            logEntry.append("status:").append(status);
        }
        if (indexResponse.has("result")) {
            String result = indexResponse.get("result").stringValue();
            logEntry.append(" ").append(logEntry(type, id, result));
        }
        if (indexResponse.has("error")) {
            logEntry.append(" ").append(indexResponse.get("error").toString());
        }
        return logEntry.toString();
    }

    static private String logEntry(@NonNull String type, @NonNull String id, @NonNull String result){
        if (DOC.equals(type)) {
            return id + ":" + result;
        } else {
            return type + ":" + id + ":" + result;
        }
    }

    public void setWriteJsonDir(@Nullable File file) {
        if (file != null) {
            if (! file.exists()) {
                if (file.mkdirs()) {
                    log.info("Created {}", file);
                } else {
                    log.info("Could not create {}", file);
                }
            }
        }
        this.writeJsonDir = file;
    }

    protected Request createRequest(@NonNull String method, @Nullable String operation) {
        if (operation == null) {
            operation = "";
        }

        assert !StringUtils.isNotEmpty(operation) || operation.startsWith("/");

        return new Request(method, "/" + getIndexName() + operation);
    }

    protected Request createGet(@Nullable String operation) {
        return createRequest(GET, operation);
    }

    protected Request createHead(@Nullable String operation) {
        return createRequest(HEAD, operation);
    }

    protected Request createPut(@Nullable String operation) {
        return createRequest(PUT, operation);
    }

    protected Request createDelete(@Nullable String operation) {
        return createRequest(Methods.METHOD_DELETE, operation);
    }

    @Override
    public void close() {
        log.info("Closing {}", clientFactory);
        CloseableIterator.closeQuietly(clientFactory);
        clientFactory = null;
    }

    @Override
    public String toString() {
        StringBuilder builder =  new StringBuilder("IndexHelper{" + getIndexName() + " ");
        builder.append(clientFactory);
        if (aliases != null && ! aliases.isEmpty()) {
            builder.append(", ").append(aliases);
        }
        if (writeJsonDir != null) {
            builder.append(", writeJsonDir=").append(writeJsonDir);
        }
        builder.append('}');
        return builder.toString();
    }

    static protected void writeJson(SimpleLogger log, File writeJsonDir, Collection<BulkRequestEntry> requests) {
        for (BulkRequestEntry request: requests) {
            ObjectNode actionLine = request.getAction();
            if (actionLine.has("index")) {
                writeJson(log, writeJsonDir, actionLine.get("index").get(Fields.ID).stringValue(), request.getSource());
            }
        }
    }

    static protected void writeJson(SimpleLogger log, File  writeJsonDir, String id, JsonNode jsonNode) {
        if (writeJsonDir != null) {
            File file = new File(writeJsonDir, id.replace(
                File.separator, "_"
            ) + ".json");
            try (OutputStream out = Files.newOutputStream(file.toPath())) {
                Jackson3Mapper.PRETTY.writer().writeValue(out, jsonNode);
                log.info("Wrote {}", file);
            } catch (IOException e) {
                log.error(e.getMessage(), e);
            }
        }
    }

    public void waitForHealth()  {
        waitForHealth(client(), log.prefixedWith(clientFactory + ": " + this));
    }

    public static void waitForHealth(RestClient client, SimpleLogger log) {
        waitForHealth(client, log, Duration.ofMinutes(1));
    }
    public static void waitForHealth(RestClient client, SimpleLogger log, Duration timeOut) {
        waitForHealth(client, log, timeOut, Status.green);
    }

    @Deprecated
    public static void waitForHealth(RestClient client, SimpleLogger log, Duration timeOut, String waitForStatus) {
        waitForHealth(client, log, timeOut, Status.valueOf(waitForStatus));
    }

    public static void waitForHealth(RestClient client, SimpleLogger log, Duration timeOut, Status waitForStatus) {
        int count = 1;
        Instant start = Instant.now();
        while (true) {
            if (Instant.now().isAfter(start.plus(timeOut))) {
                throw new RuntimeException("%s not healthy after %s".formatted(client, timeOut));
            }
            try {
                try {
                    Request request = new Request(GET, "/_cluster/health");
                    request.setOptions(request.getOptions()
                    .toBuilder()
                    .addParameter("wait_for_status", waitForStatus.name())
                    .addParameter("timeout", "10s")
                    .addHeader("accept", "application/json"));


                    Response response = client.performRequest(request);
                    JsonNode clusterHealth = LENIENT
                        .readerFor(JsonNode.class)
                        .readValue(response.getEntity().getContent());
                } catch (ResponseException re) {
                    log.warn(re.getMessage());
                }

                Request request = new Request(GET, "/_cluster/health");
                request.setOptions(request.getOptions()
                    .toBuilder()
                    .addHeader("accept", "application/json"));

                Response response = client.performRequest(request);
                JsonNode clusterHealth = LENIENT
                    .readerFor(JsonNode.class)
                    .readValue(response.getEntity().getContent());
                Status status = Status.valueOf(clusterHealth.get("status").stringValue());
                log.info("status {}", status);
                boolean serviceIsUp = status.compareTo(waitForStatus) >= 0;
                if (serviceIsUp) {
                    break;
                } else {
                    log.warn("Not green? Trying again. ({})", status);
                }
                sleepSeconds(2);
            } catch (JacksonException e) {
                log.info("For {}: {} {}", client, client.getClass(), e.getMessage());
                sleepSeconds(2);
            } catch (RuntimeException ee) {
                throw ee;
            } catch (Exception e){
                log.info("For {}: {} {}", client, client.getClass(), e.getMessage());
                sleepSeconds(2);
            }

        }
    }

    private static void sleepSeconds(int seconds) {
        try {
            SECONDS.sleep(seconds);
        } catch (InterruptedException ignored) {

        }
    }


    public record RoutedId(String id, String routing) {
    }
}
