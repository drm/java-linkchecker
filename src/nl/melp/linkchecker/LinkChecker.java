package nl.melp.linkchecker;

import nl.melp.linkchecker.Fetcher.Result;
import nl.melp.redis.Redis;
import nl.melp.redis.collections.ISerializer;
import nl.melp.redis.collections.SerializedHashMap;
import nl.melp.redis.collections.Serializers;
import org.apache.http.impl.client.CloseableHttpClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.ConnectException;
import java.net.URI;
import java.security.KeyManagementException;
import java.security.KeyStoreException;
import java.security.NoSuchAlgorithmException;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

public class LinkChecker {
	private static final Logger logger = LoggerFactory.getLogger(LinkChecker.class);
	public static final int EXIT_INCOMPLETE = 3;

	final Status status;
	private final RunConfig config;
	private final ExecutorService executor;
	private final ScheduledExecutorService loggerService;
	private final Fetcher fetcher;
	private final CloseableHttpClient httpClient;
	private final LogMonitor logMonitor;
	private final AtomicInteger failures = new AtomicInteger(0);

	public LinkChecker(RunConfig config, Status status, Fetcher fetcher) {
		this.fetcher = fetcher;
		this.status = status;
		this.config = config;

		AtomicInteger counter = new AtomicInteger(0);
		this.executor = Executors.newFixedThreadPool(config.getNumThreads(), runnable -> {
			Thread t = new Thread(runnable);
			t.setName("http-client-" + counter.incrementAndGet());
			return t;
		});
		this.loggerService = Executors.newScheduledThreadPool(1, runnable -> {
			Thread t = new Thread(runnable);
			t.setDaemon(true);
			t.setName("log-monitor");
			return t;
		});
		this.httpClient = config.createHttpClient();
		this.logMonitor = new LogMonitor(logger, this.status);
	}

	/**
	 * Crawls until the queue is drained, then, with --recheck-delay, fetches the failed URLs once more. Returns
	 * the number of fetches that died with an unexpected exception; their URLs are left without a status.
	 */
	public int run() throws InterruptedException {
		loggerService.scheduleAtFixedRate(logMonitor::log, 0, 5, TimeUnit.SECONDS);

		crawl(config.hasFlag("resume"));
		if (config.getRecheckDelay() > 0) {
			recheck(config.getRecheckDelay());
			if (status.numPending() > 0) {
				// A page that recovered may have linked to URLs not seen before.
				crawl(true);
			}
		}

		executor.shutdown();
		loggerService.shutdown();
		return failures.get();
	}

	private void crawl(boolean skipResolved) throws InterruptedException {
		Semaphore inFlight = new Semaphore(config.getNumThreads());
		List<Future<?>> pending = new ArrayList<>();
		int i = 0;
		int size = status.urls.size();
		for (final URI url : status.urls) {
			i++;
			if (!(skipResolved && status.statuses.containsKey(url))) {
				submit(inFlight, pending, url, status::add);
			}

			if (i >= size) {
				size = status.urls.size();
				if (i >= size) {
					// The queue looks drained, but the fetches in flight may still add to it.
					await(pending, true);
				}
			} else if (pending.size() >= 2 * config.getNumThreads()) {
				await(pending, false);
			}
		}
		await(pending, true);
	}

	/** Fetches every URL that failed in a way that may pass later, and keeps the new status of those that pass. */
	private void recheck(int delaySeconds) throws InterruptedException {
		List<URI> failed = new ArrayList<>();
		status.snapshotStatuses().forEach((url, code) -> {
			if (isRecheckable(code)) {
				failed.add(url);
			}
		});
		if (failed.isEmpty()) {
			return;
		}
		logger.info("Rechecking {} failed urls in {} seconds", failed.size(), delaySeconds);
		Thread.sleep(delaySeconds * 1000L);

		Semaphore inFlight = new Semaphore(config.getNumThreads());
		List<Future<?>> pending = new ArrayList<>();
		AtomicInteger recovered = new AtomicInteger(0);
		for (URI url : failed) {
			submit(inFlight, pending, url, result -> {
				if (!isErrorStatus(result.getStatusCode())) {
					recovered.incrementAndGet();
					status.reasons.remove(url);
					status.add(result);
				}
			});
			if (pending.size() >= 2 * config.getNumThreads()) {
				await(pending, false);
			}
		}
		await(pending, true);
		logger.info("Recheck: {} of {} failed urls passed", recovered.get(), failed.size());
	}

	private void submit(Semaphore inFlight, List<Future<?>> pending, URI url, Consumer<Result> record) throws InterruptedException {
		inFlight.acquire();
		pending.add(executor.submit(() -> {
			try {
				if (this.config.getDelayMs() > 0) {
					Thread.sleep(this.config.getDelayMs());
				}
				logger.trace("OPENING " + url);
				record.accept(fetcher.fetch(httpClient, url));
			} catch (IllegalArgumentException e) {
				logger.warn(String.format("Error opening url %s (%s: %s); referred to by (at least) %s", url, e.getClass().getCanonicalName(), e.getMessage(), new HashSet<>(status.reverseLinks.get(url))));
				record.accept(new Result(url, 0, null, null));
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				record.accept(new Result(url, 0, null, null));
			} finally {
				inFlight.release();
			}
		}));
	}

	private void await(List<Future<?>> pending, boolean all) throws InterruptedException {
		Iterator<Future<?>> it = pending.iterator();
		while (it.hasNext()) {
			Future<?> f = it.next();
			if (!all && !f.isDone()) {
				continue;
			}
			try {
				f.get();
			} catch (ExecutionException e) {
				failures.incrementAndGet();
				logger.error("A fetch died: " + e.getCause(), e.getCause());
			}
			it.remove();
		}
	}

	public static void main(String[] rawArgs) throws InterruptedException, IOException, KeyManagementException, NoSuchAlgorithmException, KeyStoreException {
		final RunConfig config = new RunConfig(logger, rawArgs);
		int failures;
		int unresolved;

		try (Redis.Managed redis = config.connect()) {
			Status status = config.createStatus(redis);
			ISerializer<String> strings = Serializers.of(String.class);
			Map<String, String> timestamps = new SerializedHashMap<>(strings, strings, redis, config.prefixKeyName("timestamps"));
			if (config.hasFlag("reset")) {
				timestamps.clear();
			}
			timestamps.remove("stop");
			timestamps.put(config.hasFlag("reset") ? "start" : "resume", now());

			LinkChecker linkChecker = new LinkChecker(config, status, new Fetcher(logger, config, new HtmlExtractor(logger), new URIResolver(logger)));
			failures = linkChecker.run();
			timestamps.put("stop", now());
			unresolved = status.numPending();
			config.report(redis, linkChecker);
		} catch (ConnectException e) {
			throw new RuntimeException(String.format("Error connecting to redis at %s:%s", config.getRedisHost(), config.getRedisPort()), e);
		}

		if (!config.hasFlag("resume") && !config.hasFlag("reset") && !config.hasFlag("report")) {
			System.err.println("None of --resume, --reset or --report given, no action taken.");
		}
		if (failures > 0 || unresolved > 0) {
			System.err.printf("Incomplete: %d fetches died, %d queued urls have no status%n", failures, unresolved);
			System.exit(EXIT_INCOMPLETE);
		}
	}

	private static String now() {
		return ZonedDateTime.now(ZoneOffset.UTC).format(DateTimeFormatter.ISO_DATE_TIME);
	}

	public static boolean isErrorStatus(int v) {
		return v <= 0 || v >= 400;
	}

	public static boolean isRedirectStatus(int v) {
		return v >= 300 && v < 400;
	}

	/** No response, 403, 408, 429 and 5xx: the failures that a later request may not get. */
	public static boolean isRecheckable(int v) {
		return v <= 0 || v == 403 || v == 408 || v == 429 || v >= 500;
	}

	public static boolean isReportable(int v) {
		return isErrorStatus(v) || isRedirectStatus(v);
	}
}
