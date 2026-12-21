package nl.melp.linkchecker;

import nl.melp.redis.Redis;
import nl.melp.redis.collections.ISerializer;
import nl.melp.redis.collections.SerializedHashMap;
import nl.melp.redis.collections.Serializers;
import org.apache.http.config.RegistryBuilder;
import org.apache.http.conn.socket.ConnectionSocketFactory;
import org.apache.http.conn.socket.PlainConnectionSocketFactory;
import org.apache.http.conn.ssl.NoopHostnameVerifier;
import org.apache.http.conn.ssl.SSLConnectionSocketFactory;
import org.apache.http.impl.client.CloseableHttpClient;
import org.apache.http.impl.client.HttpClients;
import org.apache.http.impl.conn.PoolingHttpClientConnectionManager;
import org.apache.http.ssl.SSLContextBuilder;
import org.slf4j.Logger;

import javax.net.ssl.SSLContext;
import java.io.IOException;
import java.net.URI;
import java.security.KeyManagementException;
import java.security.KeyStoreException;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

public class RunConfig {
	public static final String DEFAULT_REDIS_PREFIX = "nl.melp.linkchecker.LinkChecker";
	public static final int DEFAULT_THREADS = 40;
	public static final int DEFAULT_MAX_REFERERS = 20;

	private final Map<String, Set<String>> opts;
	private final Map<String, String> rawOpts;
	private final Set<String> flags;
	private final List<String> args;
	private final Set<String> localHosts = new HashSet<>();
	private final String redisHost;
	private final int redisPort;
	private final Logger logger;
	private final PoolingHttpClientConnectionManager connectionManager;

	public RunConfig(Logger logger, String... rawArgs) throws KeyStoreException, NoSuchAlgorithmException, KeyManagementException {
		this.logger = logger;

		this.opts = new HashMap<>();
		this.rawOpts = new HashMap<>();
		this.flags = new HashSet<>();
		this.args = new LinkedList<>();

		for (String s : rawArgs) {
			if (s.startsWith("--")) {
				int eq = s.indexOf('=');
				if (eq >= 0) {
					String optName = s.substring(2, eq);
					rawOpts.put(optName, s.substring(eq + 1));
					String[] values = s.substring(eq + 1).split(",");
					opts.computeIfAbsent(optName, k -> new LinkedHashSet<>()).addAll(Arrays.asList(values));
				} else {
					flags.add(s.substring(2));
				}
			} else {
				args.add(s);
			}
		}

		redisHost = opt("redis-host", System.getProperty("redis.host", "localhost"));
		redisPort = Integer.parseInt(opt("redis-port", System.getProperty("redis.port", "6379")));

		for (String startUri : args) {
			localHosts.add(URI.create(startUri).getHost());
		}

		if (isIgnoreSslErrors()) {
			final SSLContext sslContext = new SSLContextBuilder()
				.loadTrustMaterial(null, (x509CertChain, authType) -> true)
				.build();

			connectionManager = new PoolingHttpClientConnectionManager(
				RegistryBuilder.<ConnectionSocketFactory>create()
					.register("http", PlainConnectionSocketFactory.INSTANCE)
					.register("https", new SSLConnectionSocketFactory(sslContext, NoopHostnameVerifier.INSTANCE))
					.build()
			);
		} else {
			connectionManager = new PoolingHttpClientConnectionManager();
		}
		// Every worker may be on the same host (the site being checked), so the per-route limit must admit them all.
		connectionManager.setDefaultMaxPerRoute(getNumThreads());
		connectionManager.setMaxTotal(getNumThreads());
		connectionManager.setValidateAfterInactivity(1000);
	}

	private String opt(String name, String defaultValue) {
		Set<String> values = opts.get(name);
		return values == null || values.isEmpty() ? defaultValue : values.iterator().next();
	}

	private int intOpt(String name, int defaultValue) {
		return Integer.parseInt(opt(name, Integer.toString(defaultValue)));
	}

	public List<String> getArgs() {
		return args;
	}

	public boolean hasFlag(String flag) {
		return flags.contains(flag);
	}

	public String getRedisHost() {
		return redisHost;
	}

	public int getRedisPort() {
		return redisPort;
	}

	public int getRedisDb() {
		return intOpt("redis-db", 0);
	}

	public String getRedisPrefix() {
		return opt("redis-prefix", DEFAULT_REDIS_PREFIX);
	}

	public String prefixKeyName(String s) {
		return getRedisPrefix() + "." + s;
	}

	public boolean shouldFollowLinks(URI context, URI url) {
		if (opts.containsKey("include")) {
			for (String s : opts.get("include")) {
				if (url.getPath().matches(s)) {
					logger.trace("URL " + url + " matches pattern " + s + "; including");
					return true;
				}
			}

			return false;
		}
		if (opts.containsKey("ignore")) {
			for (String s : opts.get("ignore")) {
				if (url.toString().matches(s)) {
					logger.trace("URL " + url + " matches pattern " + s + "; ignoring");
					return false;
				}
			}
		}
		if (localHosts.contains(url.getHost())) {
			return true;
		}
		if (hasFlag("follow-from-local")) {
			return localHosts.contains(context.getHost());
		}
		return false;
	}

	/** On the host of a start URL. */
	public boolean isLocal(URI url) {
		return localHosts.contains(url.getHost());
	}

	public boolean keepsExternalReferers() {
		return hasFlag("external-referers");
	}

	public boolean shouldExtractLinks(URI context) {
		return !flags.contains("no-follow") && localHosts.contains(context.getHost());
	}

	public int getNumThreads() {
		return intOpt("threads", DEFAULT_THREADS);
	}

	public int getDelayMs() {
		return intOpt("delay-ms", 0);
	}

	/** 0 means unlimited. */
	public int getMaxUrls() {
		return intOpt("max-urls", 0);
	}

	public int getMaxReferers() {
		return intOpt("max-referers", DEFAULT_MAX_REFERERS);
	}

	/** The whole value, commas included. */
	public String getUserAgent() {
		return rawOpts.getOrDefault("user-agent", Fetcher.DEFAULT_USER_AGENT);
	}

	/** Seconds to wait after the crawl before fetching the failed URLs once more; 0 means no re-check. */
	public int getRecheckDelay() {
		return intOpt("recheck-delay", 0);
	}

	public boolean isIgnoreSslErrors() {
		return hasFlag("ignore-ssl-errors");
	}

	public boolean shouldReportAll() {
		return hasFlag("report-all");
	}

	public Status createStatus(Redis redis) {
		return new nl.melp.linkchecker.backend.Redis(redis, logger, this);
	}

	public Redis.Managed connect() throws IOException {
		Redis.Managed redis = Redis.connect(getRedisHost(), getRedisPort());
		if (getRedisDb() != 0) {
			redis.call("SELECT", Integer.toString(getRedisDb()));
		}
		return redis;
	}

	public void report(Redis redis, LinkChecker linkchecker) {
		if (!hasFlag("report")) {
			return;
		}
		ISerializer<String> stringSerializer = Serializers.of(String.class);
		Map<String, String> report = new SerializedHashMap<>(stringSerializer, stringSerializer, redis, prefixKeyName("report.statuses"));
		Map<String, String> refers = new SerializedHashMap<>(stringSerializer, stringSerializer, redis, prefixKeyName("report.referers"));
		Map<String, String> invalid = new SerializedHashMap<>(stringSerializer, stringSerializer, redis, prefixKeyName("report.invalid"));
		Map<String, String> reportReasons = new SerializedHashMap<>(stringSerializer, stringSerializer, redis, prefixKeyName("report.reasons"));

		Status status = linkchecker.status;
		Map<URI, Integer> statuses = status.snapshotStatuses();
		logger.info("Building report for " + statuses.size() + " keys and " + status.invalidUrls.size() + " invalids");
		Map<URI, String> reasons = new HashMap<>(status.reasons);
		report.clear();
		refers.clear();
		invalid.clear();
		reportReasons.clear();

		statuses.forEach((k, v) -> {
			if (shouldReportAll() || LinkChecker.isReportable(v)) {
				report.put(k.toString(), Integer.toString(v));
				refers.put(k.toString(), status.reverseLinks.get(k).stream().map(URI::toString).collect(Collectors.joining("\n")));
				if (LinkChecker.isReportable(v) && reasons.containsKey(k)) {
					reportReasons.put(k.toString(), reasons.get(k));
				}
			} else if (status.keepsReferers(k)) {
				String referers = status.reverseLinks.get(k).stream().map(URI::toString).collect(Collectors.joining("\n"));
				if (!referers.isEmpty()) {
					refers.put(k.toString(), referers);
				}
			}
		});
		Map<String, Set<URI>> inverse = new HashMap<>();

		status.invalidUrls.forEach((uri, links) -> {
			invalid.put(uri.toString(), String.join("\n", links));
			for (String link : links) {
				inverse.computeIfAbsent(link, l -> new HashSet<>()).add(uri);
			}
		});
		inverse.forEach((s, uri) -> {
			report.put(s, "0");
			refers.put(s, uri.stream().map(URI::toString).collect(Collectors.joining("\n")));
		});

		status.report(shouldReportAll(), statuses);
	}

	public CloseableHttpClient createHttpClient() {
		return HttpClients.createMinimal(connectionManager);
	}
}
