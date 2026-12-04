package nl.vpro.elasticsearchclient;

import lombok.Data;
import lombok.SneakyThrows;
import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.security.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import javax.net.ssl.SSLContext;
import jakarta.annotation.PostConstruct;

import org.apache.commons.lang3.StringUtils;
import org.apache.http.HttpHost;
import org.apache.http.auth.AuthScope;
import org.apache.http.auth.UsernamePasswordCredentials;
import org.apache.http.client.CredentialsProvider;
import org.apache.http.conn.ssl.*;
import org.apache.http.impl.client.BasicCredentialsProvider;
import org.apache.http.ssl.SSLContexts;
import org.elasticsearch.client.RestClient;
import org.elasticsearch.client.RestClientBuilder;
import org.jspecify.annotations.Nullable;
import org.meeuw.time.TimeUtils;
import org.slf4j.LoggerFactory;

import nl.vpro.elasticsearch.WrongCluster;
import nl.vpro.jmx.MBeans;
import nl.vpro.logging.simple.SimpleLogger;
import org.meeuw.time.TimeUtils;

import static nl.vpro.logging.simple.Slf4jSimpleLogger.slf4j;


/**
 * @author Michiel Meeuwissen
 * @since 1.75
 */
@Slf4j
@Data
public class ClientElasticSearchFactory implements AsyncESClientFactory, ClientElasticSearchFactoryMXBean, ESClientBuilderFactory {

    private static int instances = 0;

    private String     clusterName;
    private HttpHost[] hosts;
    private String     basicUser;
    private String     basicPassword;
    private Duration socketTimeout = Duration.ofSeconds(60);
    private Duration connectionTimeout = Duration.ofSeconds(5);
    private Duration connectTimeout = Duration.ofSeconds(5);
    private Duration maxRetryTimeout = Duration.ofSeconds(60);
    private RestClientBuilder clientBuilder;
    private volatile RestClient client;
    /**
     * The check of {@link #client}, shared by all callers of {@link #clientAsync(String, Consumer)}. Guarded by {@code this}.
     */
    @lombok.Getter(lombok.AccessLevel.NONE)
    @lombok.Setter(lombok.AccessLevel.NONE)
    private CompletableFuture<RestClient> checkedClient;
    private boolean registerMBean = true;
    private boolean ignoreSSL = false;

    private List<RestClientBuilder.HttpClientConfigCallback> clientConfigCallbacks;

    private final Map<String, CompletableFuture<RestClient>> clients = new ConcurrentHashMap<>();
    private final int instance = instances++;


    @PostConstruct
    @SneakyThrows
    public void init() {
        log.info("Found {}", this);
        if (registerMBean) {
            String name = instance + "-" + clusterName;
            MBeans.registerBean(this, name);
        }
    }

    @Override
    public void setHosts(HttpHost... hosts) {
        this.hosts = hosts;
        invalidate();
    }

    public void setHost(HttpHost host) {
        this.hosts = new HttpHost[] {host};
        invalidate();
    }

    @Override
    public String invalidate() {
        String keys = clients.keySet().toString();
        closeClient(true);
        return "Cleared " + keys;
    }

    @Override
    public String getClients() {
        return clients.entrySet().toString();
    }

    @Override
    public CompletableFuture<RestClient> clientAsync(
        @Nullable String logName, Consumer<RestClient> callback) {
        if (logName == null) {
            logName = "NULL";
        }
        final SimpleLogger l = slf4j(LoggerFactory.getLogger(logName));
        final boolean[] created = {false};
        final CompletableFuture<RestClient> future = clients.computeIfAbsent(logName, (ln) -> {
            created[0] = true;
            return checkedClient(l);
        });
        if (created[0]) {
            future.thenAccept(callback);
        }
        return future;
    }

    /**
     * Returns the future for the current client, creating the client (and checking it, e.g. on cluster name) if needed. All callers share
     * this future, so nobody gets the client before the check is complete. If the check fails, the client is discarded (see
     * {@link #discard(CompletableFuture, RestClient)}), so that a next call creates and checks a new one.
     */
    private synchronized CompletableFuture<RestClient> checkedClient(SimpleLogger l) {
        if (checkedClient == null || client == null) {
            createClientBuilderIfNeeded();
            final RestClient created = clientBuilder.build();
            log.info("Created {}", created);
            client = created;
            final CompletableFuture<RestClient> check = check(l, created);
            checkedClient = check;
            // async: it may be completed already, and we are inside computeIfAbsent and holding the lock now
            check.whenCompleteAsync((c, e) -> {
                if (e != null) {
                    discard(check, created);
                }
            });
        }
        return checkedClient;
    }

    private CompletableFuture<RestClient> check(SimpleLogger l, RestClient client) {
        final CompletableFuture<RestClient> future = new CompletableFuture<>();
        final HttpHost[] hosts = getHttpHosts();
        IndexHelper.getClusterName(l, client)
            .whenComplete((foundClusterName, exception) -> {
                if (exception != null) {
                    future.completeExceptionally(exception);
                    return;
                }
                if (clusterName != null && !clusterName.equals(foundClusterName)) {
                    future.completeExceptionally(
                        new WrongCluster(Arrays.toString(hosts) + ": Connected to wrong cluster ('" + foundClusterName + "' != '" + clusterName + "')"));
                    return;
                }
                future.complete(client);
                if (foundClusterName == null) {
                    l.info("No cluster name found");
                } else {
                    l.info("Connected to cluster '{}'", foundClusterName);
                }
            });
        return future;
    }

    /**
     * A failed check (wrong cluster, cluster not (yet) available, ...) must not be cached: forget about the client, so a next call can try again.
     */
    private void discard(CompletableFuture<RestClient> failedCheck, RestClient failedClient) {
        synchronized (this) {
            if (checkedClient == failedCheck) {
                checkedClient = null;
                client = null;
            }
        }
        clients.values().removeIf(f -> f == failedCheck);
        try {
            failedClient.close();
        } catch (IOException e) {
            log.warn(e.getMessage(), e);
        }
    }

    private synchronized boolean createClientBuilderIfNeeded() {
        if (clientBuilder == null) {
            HttpHost[] hosts = getHttpHosts();
            clientBuilder = RestClient
                .builder(hosts);

            clientBuilder
                .setHttpClientConfigCallback((hacb) -> {
                    if (clientConfigCallbacks != null) {
                        clientConfigCallbacks.forEach(a -> a.customizeHttpClient(hacb));
                    }
                    setupAuthorizationIfNecessary().customizeHttpClient(hacb);
                    ignoreSSL().customizeHttpClient(hacb);
                    return hacb;
                })
                .setRequestConfigCallback(
                    requestConfigBuilder -> requestConfigBuilder
                        .setConnectTimeout((int) connectTimeout.toMillis())
                        .setSocketTimeout((int) socketTimeout.toMillis())
                        .setConnectionRequestTimeout((int) connectionTimeout.toMillis())
                );
                //.setMaxRetryTimeout((int) maxRetryTimeout.toMillis())

            log.info("Created {}: {}", Arrays.asList(hosts), clientBuilder);
            return true;
        } else {
            return false;
        }
    }

    public void setHttpHosts(HttpHost... hosts) {
        this.hosts = hosts;
    }

    public HttpHost[] getHttpHosts() {
        return hosts;
    }

    @Override
    public void setHosts(String hosts) {
        final Pattern pattern = Pattern.compile("\\((.*)\\):(\\d+)");
        final Matcher matcher = pattern.matcher(hosts);

        final String toSplit = matcher.matches() ? matcher.group(1) : hosts;
        final int defaultPort = matcher.matches() ? Integer.parseInt(matcher.group(2)) : 9200;

        HttpHost[] httpHosts = Arrays.stream(toSplit.split(("\\s*,\\s*")))
            .filter(s -> !s.isEmpty())
            .map(s -> {
                if (! s.startsWith("http:") && ! s.startsWith("https:") && ! s.contains(":")) {
                    s = s + ":" + defaultPort;
                }
                if (s.endsWith("/")) {
                    s = s.substring(0, s.length() - 1);
                }
                return s;
            })
            .map(HttpHost::create)
            .toArray(HttpHost[]::new);
        if (httpHosts.length == 0) {
            httpHosts = new HttpHost[] {HttpHost.create("localhost:9200")};
            log.info("No http hosts configured, defaulting to {}", Arrays.asList(httpHosts));
        }
        this.hosts = httpHosts;
    }

    @Override
    public String getHosts() {
        return Arrays.stream(hosts).map(HttpHost::toHostString).collect(Collectors.joining(","));
    }

    @Deprecated
    public void setUnicastHosts(String hosts) {
        setHosts(hosts);
    }

    @Override
    public RestClientBuilder getClientBuilder() {
        createClientBuilderIfNeeded();
        return clientBuilder;
    }


    @Override
    public String toString() {
        return logString() + ":" + client;
    }

    @Override
    public String logString() {
        return Arrays.stream(hosts).findFirst().map(HttpHost::toHostString).orElse("<empty>");
    }

    public void setSocketTimeoutDuration(String socketTimeout) {
        this.socketTimeout = TimeUtils.parseDuration(socketTimeout).orElse(this.socketTimeout);
        invalidate();
    }

    public void setConnectionTimeoutDuration(String connectionTimeout) {
        this.connectionTimeout = TimeUtils.parseDuration(connectionTimeout).orElse(this.connectionTimeout);
        invalidate();
    }

    public void setConnectTimeoutDuration(String connectTimeout) {
        this.connectTimeout = TimeUtils.parseDuration(connectTimeout).orElse(this.connectTimeout);
        invalidate();
    }

    public void setMaxRetryTimeoutDuration(String maxRetryTimeout) {
        this.maxRetryTimeout = TimeUtils.parseDuration(maxRetryTimeout).orElse(this.maxRetryTimeout);
        invalidate();
    }

    /**
     * Closes the current client. The cached futures are cleared too, so a next call will create (and check) a new client.
     */
    public void shutdown() {
        closeClient(false);
    }

    private void closeClient(boolean resetBuilder) {
        final RestClient toClose;
        synchronized (this) {
            toClose = client;
            client = null;
            checkedClient = null;
            if (resetBuilder) {
                clientBuilder = null;
            }
        }
        // Not while holding the lock: clientAsync may be inside computeIfAbsent, waiting for it in checkedClient.
        clients.clear();
        if (toClose != null) {
            try {
                toClose.close();
            } catch (IOException e) {
                log.error(e.getMessage(), e);
            }
        }
    }

    protected RestClientBuilder.HttpClientConfigCallback setupAuthorizationIfNecessary() {
        return httpClientBuilder -> {
            if (StringUtils.isNotBlank(basicUser)) {
                CredentialsProvider credsProvider = new BasicCredentialsProvider();
                credsProvider.setCredentials(AuthScope.ANY,
                    new UsernamePasswordCredentials(basicUser, basicPassword));

                httpClientBuilder.setDefaultCredentialsProvider(credsProvider);
            }
            return httpClientBuilder;
        };
    }

    protected RestClientBuilder.HttpClientConfigCallback  ignoreSSL() {
        return httpClientBuilder ->  {
            if (ignoreSSL) {
                try {
                    SSLContext sslcontext = SSLContexts
                        .custom()
                        .loadTrustMaterial(TrustAllStrategy.INSTANCE)
                        .build();
                    SSLConnectionSocketFactory sslSocketFactory = new SSLConnectionSocketFactory(
                        sslcontext, NoopHostnameVerifier.INSTANCE);
                    httpClientBuilder.setSSLHostnameVerifier((s, sslSession) -> true);
                    httpClientBuilder.setSSLContext(sslcontext);
                } catch (NoSuchAlgorithmException | KeyStoreException | KeyManagementException e) {
                    e.printStackTrace();
                }
            }
            return httpClientBuilder;
        };
    }

    @Override
    public void close() {
        shutdown();
    }
}
