package nl.melp.linkchecker;

import nl.melp.linkchecker.Fetcher.Result;
import nl.melp.linkchecker.backend.InMemory;
import nl.melp.redis.Redis;
import org.apache.http.impl.client.CloseableHttpClient;
import org.junit.Assert;
import org.junit.Assume;
import org.junit.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.URI;
import java.security.KeyManagementException;
import java.security.KeyStoreException;
import java.security.NoSuchAlgorithmException;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

public class LinkCheckerTest {
	private static Logger logger = LoggerFactory.getLogger(LinkCheckerTest.class);

	/** The redis the integration tests use; they are skipped when it is not there. */
	static Redis.Managed redis() {
		String host = System.getenv().getOrDefault("REDIS_HOST", "localhost");
		int port = Integer.parseInt(System.getenv().getOrDefault("REDIS_PORT", "6379"));
		try {
			return Redis.connect(host, port);
		} catch (IOException e) {
			Assume.assumeNoException("no redis at " + host + ":" + port, e);
			return null;
		}
	}

	private static class MockStatus extends InMemory {
		public MockStatus(RunConfig config) {
			super(logger, config);
		}

		public MockStatus(RunConfig config, Status previousStatus) {
			super(
				logger,
				config,
				previousStatus.statuses,
				previousStatus.urls,
				previousStatus.reverseLinks,
				previousStatus.invalidUrls,
				previousStatus.redirects,
				previousStatus.reasons
			);
		}
	}

	private static class MockRunConfig extends RunConfig {
		public MockRunConfig(String... rawArgs) throws KeyStoreException, NoSuchAlgorithmException, KeyManagementException {
			super(logger, rawArgs);
		}
	}

	private static class MockFetcher extends Fetcher {
		private final Map<String, Result> stubs;
		private final long sleep;
		private final Map<URI, AtomicInteger> fetchCounts = new HashMap<>();


		public MockFetcher(long sleep, Logger logger, Map<String, Result> stubs) {
			super(logger, null, null, null);
			this.sleep = sleep;
			this.stubs = stubs;
		}

		@Override
		public Result fetch(CloseableHttpClient httpClient, URI url) {
			synchronized (fetchCounts) {
				if (!fetchCounts.containsKey(url)) {
					fetchCounts.put(url, new AtomicInteger(0));
				}
				fetchCounts.get(url).incrementAndGet();
			}

			if (this.sleep > 0) {
				try {
					Thread.sleep(this.sleep);
				} catch (InterruptedException e) {
					throw new RuntimeException(e);
				}
			}
			if (!stubs.containsKey(url.toString())) {
				throw new IllegalStateException("Invalid stub requested: " + url);
			}
			return stubs.get(url.toString());
		}

		public MockFetcher setStatus(URI s, int statusCode) {
			final String strUrl = s.toString();
			stubs.put(strUrl, new Fetcher.Result(s, statusCode, stubs.get(strUrl).getReferredLinks(), stubs.get(strUrl).getInvalidLinks()));
			return this;
		}

		public boolean remove(URI uri, String invalidLink) {
			return stubs.get(uri.toString()).getInvalidLinks().remove(invalidLink);
		}

		public int getFetchCount(URI uri) {
			return fetchCounts.containsKey(uri) ? fetchCounts.get(uri).get() : 0;
		}

		public Map<URI, AtomicInteger> getFetchCounts() {
			return fetchCounts;
		}
	}

	private static URI u(String s) {
		return URI.create(s);
	}

	private static Result page(String url, int status, String... links) {
		Set<URI> referred = new HashSet<>();
		for (String link : links) {
			referred.add(u(link));
		}
		return new Result(u(url), status, referred, new HashSet<>());
	}

	@Test
	public void testRunInMemory() throws NoSuchAlgorithmException, KeyStoreException, KeyManagementException, InterruptedException {
		MockStatus initialState = new MockStatus(new MockRunConfig());

		testRunWithInitialState(initialState);
		testRunWithInitialState(initialState);
	}

	@Test
	public void testRunInRedis() throws NoSuchAlgorithmException, KeyStoreException, KeyManagementException, InterruptedException, IOException {
		try (Redis.Managed redis = redis()) {
			Status redisState = new MockRunConfig().createStatus(redis);

			testRunWithInitialState(redisState);
			testRunWithInitialState(redisState);
		}
	}

	private void testRunWithInitialState(Status initialState) throws KeyStoreException, NoSuchAlgorithmException, KeyManagementException, InterruptedException {
		MockRunConfig config = new MockRunConfig("--reset", "http://localhost:8080");
		MockStatus status = new MockStatus(config, initialState);
		final MockFetcher fetcher = new MockFetcher(
			1L,
			logger,
			new HashMap<>() {{
				put(
					"http://localhost:8080/",
					new Result(
						URI.create("http://localhost:8080/"),
						200,
						new HashSet<>(Set.of(URI.create("http://localhost:8080/"), URI.create("http://localhost:8080/abc"), URI.create("http://localhost:8080/xyz"))),
						new HashSet<>()
					)
				);
				put(
					"http://anotherhost/",
					new Result(
						URI.create("http://anotherhost/"),
						404,
						null,
						null
					)
				);
				put(
					"http://anotherhost/somelink",
					new Result(
						URI.create("http://anotherhost/somelink"),
						500,
						null,
						null
					)
				);
				put(
					"http://localhost:8080/abc",
					new Result(
						URI.create("http://localhost:8080/abc"),
						200,
						new HashSet<>(Set.of(URI.create("http://localhost:8080/"))),
						new HashSet<>()
					)
				);
				put(
					"http://localhost:8080/xyz",
					new Result(
						URI.create("http://localhost:8080/xyz"),
						200,
						new HashSet<>(
							Set.of(
								URI.create("http://localhost:8080/"),
								URI.create("http://localhost:8080/xyz/1"),
								URI.create("http://localhost:8080/xyz/2")
							)
						),
						new HashSet<>(Set.of("(invalid)"))
					)
				);
				put(
					"http://localhost:8080/xyz/1",
					new Result(
						URI.create("http://localhost:8080/xyz/1"),
						200,
						new HashSet<>(Set.of(URI.create("http://anotherhost/"))),
						new HashSet<>()
					)
				);
				put(
					"http://localhost:8080/xyz/2",
					new Result(
						URI.create("http://localhost:8080/xyz/2"),
						200,
						new HashSet<>(Set.of(URI.create("http://anotherhost/"), URI.create("http://anotherhost/somelink"))),
						new HashSet<>()
					)
				);
			}}
		);

		// ---------------------------------------------------------------------------------------------------------
		// ONLY INTERNAL
		// ---------------------------------------------------------------------------------------------------------
		LinkChecker c = new LinkChecker(
			config,
			status,
			fetcher
		);

		Assert.assertEquals(1, status.urls.size());
		Assert.assertTrue(status.urls.contains(URI.create("http://localhost:8080/")));
		Assert.assertFalse(config.shouldFollowLinks(URI.create("http://localhost:8080/xyz/2"), URI.create("http://anotherhost/")));
		Assert.assertEquals(0, status.invalidUrls.size());

		Assert.assertEquals(0, c.run());

		Assert.assertEquals(5, status.statuses.size());
		Assert.assertEquals(1, status.invalidUrls.size());

		Assert.assertEquals(200, (int)status.statuses.get(URI.create("http://localhost:8080/")));
		Assert.assertEquals(200, (int)status.statuses.get(URI.create("http://localhost:8080/abc")));
		Assert.assertEquals(200, (int)status.statuses.get(URI.create("http://localhost:8080/xyz")));
		Assert.assertEquals(200, (int)status.statuses.get(URI.create("http://localhost:8080/xyz/1")));
		Assert.assertEquals(200, (int)status.statuses.get(URI.create("http://localhost:8080/xyz/2")));
		Assert.assertNull(status.statuses.get(URI.create("http://anotherhost/")));
		Assert.assertNull(status.statuses.get(URI.create("http://anotherhost/somelink")));

		Assert.assertEquals(1, fetcher.getFetchCount(URI.create("http://localhost:8080/")));
		Assert.assertEquals(1, fetcher.getFetchCount(URI.create("http://localhost:8080/abc")));
		Assert.assertEquals(1, fetcher.getFetchCount(URI.create("http://localhost:8080/xyz")));

		Assert.assertEquals(0, fetcher.getFetchCount(URI.create("http://anotherhost/")));
		Assert.assertEquals(0, fetcher.getFetchCount(URI.create("http://anotherhost/somelink")));

		Assert.assertEquals(1, status.invalidUrls.size());

		// Links that are not followed leave no referer bookkeeping behind, nor do working pages.
		Assert.assertFalse(status.reverseLinks.containsKey(URI.create("http://anotherhost/")));
		Assert.assertFalse(status.reverseLinks.containsKey(URI.create("http://localhost:8080/abc")));

		// ---------------------------------------------------------------------------------------------------------
		// RERUN WITH FOLLOW
		// ---------------------------------------------------------------------------------------------------------
		config = new MockRunConfig("--reset", "http://localhost:8080", "--follow-from-local");
		status = new MockStatus(config, status);

		c = new LinkChecker(
			config,
			status,
			fetcher
		);
		Assert.assertEquals(1, status.urls.size());
		Assert.assertEquals(0, status.invalidUrls.size());

		Assert.assertTrue(status.urls.contains(URI.create("http://localhost:8080/")));
		Assert.assertTrue(config.shouldFollowLinks(URI.create("http://localhost:8080/xyz/2"), URI.create("http://anotherhost/")));
		Assert.assertEquals(0, c.run());

		Assert.assertEquals(1, status.invalidUrls.size());
		Assert.assertTrue(status.invalidUrls.containsKey(URI.create("http://localhost:8080/xyz")));
		Assert.assertTrue(status.invalidUrls.get(URI.create("http://localhost:8080/xyz")).contains("(invalid)"));

		Assert.assertEquals(7, status.statuses.size());
		Assert.assertEquals(200, (int)status.statuses.get(URI.create("http://localhost:8080/")));
		Assert.assertEquals(200, (int)status.statuses.get(URI.create("http://localhost:8080/abc")));
		Assert.assertEquals(200, (int)status.statuses.get(URI.create("http://localhost:8080/xyz")));
		Assert.assertEquals(200, (int)status.statuses.get(URI.create("http://localhost:8080/xyz/1")));
		Assert.assertEquals(200, (int)status.statuses.get(URI.create("http://localhost:8080/xyz/2")));
		Assert.assertEquals(404, (int)status.statuses.get(URI.create("http://anotherhost/")));
		Assert.assertEquals(500, (int)status.statuses.get(URI.create("http://anotherhost/somelink")));

		Assert.assertEquals(2, fetcher.getFetchCount(URI.create("http://localhost:8080/")));
		Assert.assertEquals(2, fetcher.getFetchCount(URI.create("http://localhost:8080/abc")));
		Assert.assertEquals(2, fetcher.getFetchCount(URI.create("http://localhost:8080/xyz")));

		Assert.assertEquals(1, fetcher.getFetchCount(URI.create("http://anotherhost/")));
		Assert.assertEquals(1, fetcher.getFetchCount(URI.create("http://anotherhost/somelink")));

		// Broken links keep their referers, working ones do not.
		Assert.assertEquals(
			Set.of(URI.create("http://localhost:8080/xyz/1"), URI.create("http://localhost:8080/xyz/2")),
			new HashSet<>(status.reverseLinks.get(URI.create("http://anotherhost/")))
		);
		Assert.assertEquals(Set.of(URI.create("http://localhost:8080/xyz/2")), new HashSet<>(status.reverseLinks.get(URI.create("http://anotherhost/somelink"))));
		Assert.assertFalse(status.reverseLinks.containsKey(URI.create("http://localhost:8080/xyz/1")));

		// ---------------------------------------------------------------------------------------------------------
		// RECHECK
		// ---------------------------------------------------------------------------------------------------------
		config = new MockRunConfig("--recheck", "http://localhost:8080", "--follow-from-local");
		status = new MockStatus(config, status);
		c = new LinkChecker(
			config,
			status,
			fetcher
		);

		Assert.assertEquals(0, status.invalidUrls.size());

		final HashSet<URI> queuedItems = new HashSet<>(status.urls);
		Assert.assertEquals(3, queuedItems.size());
		Assert.assertTrue(queuedItems.contains(URI.create("http://localhost:8080/xyz")));
		Assert.assertTrue(queuedItems.contains(URI.create("http://localhost:8080/xyz/1")));
		Assert.assertTrue(queuedItems.contains(URI.create("http://localhost:8080/xyz/2")));

		fetcher.setStatus(URI.create("http://anotherhost/"), 200);
		fetcher.setStatus(URI.create("http://anotherhost/somelink"), 200);

		Assert.assertEquals(2, status.statuses.size());
		Assert.assertEquals(200, (int)status.statuses.get(URI.create("http://localhost:8080/")));
		Assert.assertEquals(200, (int)status.statuses.get(URI.create("http://localhost:8080/abc")));

		Assert.assertFalse(status.statuses.containsKey(URI.create("http://anotherhost/")));
		Assert.assertFalse(status.statuses.containsKey(URI.create("http://anotherhost/somelink")));

		Assert.assertEquals(0, c.run());

		Assert.assertEquals(1, status.invalidUrls.size());
		Assert.assertTrue(status.invalidUrls.containsKey(URI.create("http://localhost:8080/xyz")));
		Assert.assertTrue(status.invalidUrls.get(URI.create("http://localhost:8080/xyz")).contains("(invalid)"));

		Assert.assertEquals(7, status.statuses.size());
		Assert.assertEquals(200, (int)status.statuses.get(URI.create("http://localhost:8080/")));
		Assert.assertEquals(200, (int)status.statuses.get(URI.create("http://localhost:8080/abc")));
		Assert.assertEquals(200, (int)status.statuses.get(URI.create("http://localhost:8080/xyz")));
		Assert.assertEquals(200, (int)status.statuses.get(URI.create("http://localhost:8080/xyz/1")));
		Assert.assertEquals(200, (int)status.statuses.get(URI.create("http://localhost:8080/xyz/2")));
		Assert.assertEquals(200, (int)status.statuses.get(URI.create("http://anotherhost/")));
		Assert.assertEquals(200, (int)status.statuses.get(URI.create("http://anotherhost/somelink")));

		Assert.assertEquals(2, fetcher.getFetchCount(URI.create("http://localhost:8080/")));
		Assert.assertEquals(2, fetcher.getFetchCount(URI.create("http://localhost:8080/abc")));
		Assert.assertEquals(3, fetcher.getFetchCount(URI.create("http://localhost:8080/xyz")));
		Assert.assertEquals(3, fetcher.getFetchCount(URI.create("http://localhost:8080/xyz/1")));
		Assert.assertEquals(3, fetcher.getFetchCount(URI.create("http://localhost:8080/xyz/2")));

		Assert.assertEquals(2, fetcher.getFetchCount(URI.create("http://anotherhost/")));
		Assert.assertEquals(2, fetcher.getFetchCount(URI.create("http://anotherhost/somelink")));

		Assert.assertEquals(200, (int)status.statuses.get(URI.create("http://anotherhost/")));
		Assert.assertEquals(200, (int)status.statuses.get(URI.create("http://anotherhost/somelink")));

		// ---------------------------------------------------------------------------------------------------------
		// RECHECK after invalid link is fixed
		// ---------------------------------------------------------------------------------------------------------
		config = new MockRunConfig("--recheck", "http://localhost:8080", "--follow-from-local");
		status = new MockStatus(config, status);
		Assert.assertTrue(fetcher.remove(URI.create("http://localhost:8080/xyz"), "(invalid)"));
		c = new LinkChecker(
			config,
			status,
			fetcher
		);
		Assert.assertEquals(1, status.urls .size());
		Assert.assertEquals(0, c.run());

		Assert.assertEquals(7, status.statuses.size());
		Assert.assertEquals(200, (int)status.statuses.get(URI.create("http://localhost:8080/")));
		Assert.assertEquals(200, (int)status.statuses.get(URI.create("http://localhost:8080/abc")));
		Assert.assertEquals(200, (int)status.statuses.get(URI.create("http://localhost:8080/xyz")));
		Assert.assertEquals(200, (int)status.statuses.get(URI.create("http://localhost:8080/xyz/1")));
		Assert.assertEquals(200, (int)status.statuses.get(URI.create("http://localhost:8080/xyz/2")));
		Assert.assertEquals(200, (int)status.statuses.get(URI.create("http://anotherhost/")));
		Assert.assertEquals(200, (int)status.statuses.get(URI.create("http://anotherhost/somelink")));

		Assert.assertEquals(2, fetcher.getFetchCount(URI.create("http://localhost:8080/")));
		Assert.assertEquals(2, fetcher.getFetchCount(URI.create("http://localhost:8080/abc")));
		Assert.assertEquals(4, fetcher.getFetchCount(URI.create("http://localhost:8080/xyz")));
		Assert.assertEquals(3, fetcher.getFetchCount(URI.create("http://localhost:8080/xyz/1")));
		Assert.assertEquals(3, fetcher.getFetchCount(URI.create("http://localhost:8080/xyz/2")));

		Assert.assertEquals(2, fetcher.getFetchCount(URI.create("http://anotherhost/")));
		Assert.assertEquals(2, fetcher.getFetchCount(URI.create("http://anotherhost/somelink")));

		Assert.assertEquals(200, (int)status.statuses.get(URI.create("http://anotherhost/")));
		Assert.assertEquals(200, (int)status.statuses.get(URI.create("http://anotherhost/somelink")));
		// ---------------------------------------------------------------------------------------------------------
		// RECHECK after all links fixed
		// ---------------------------------------------------------------------------------------------------------
		config = new MockRunConfig("--recheck", "http://localhost:8080");
		status = new MockStatus(config, status);
		c = new LinkChecker(
			config,
			status,
			fetcher
		);
		Assert.assertEquals(0, status.urls.size());
		Assert.assertEquals(0, c.run());

		Assert.assertEquals(7, status.statuses.size());
		Assert.assertEquals(200, (int)status.statuses.get(URI.create("http://localhost:8080/")));
		Assert.assertEquals(200, (int)status.statuses.get(URI.create("http://localhost:8080/abc")));
		Assert.assertEquals(200, (int)status.statuses.get(URI.create("http://localhost:8080/xyz")));
		Assert.assertEquals(200, (int)status.statuses.get(URI.create("http://localhost:8080/xyz/1")));
		Assert.assertEquals(200, (int)status.statuses.get(URI.create("http://localhost:8080/xyz/2")));
		Assert.assertEquals(200, (int)status.statuses.get(URI.create("http://anotherhost/")));
		Assert.assertEquals(200, (int)status.statuses.get(URI.create("http://anotherhost/somelink")));

		Assert.assertEquals(2, fetcher.getFetchCount(URI.create("http://localhost:8080/")));
		Assert.assertEquals(2, fetcher.getFetchCount(URI.create("http://localhost:8080/abc")));
		Assert.assertEquals(4, fetcher.getFetchCount(URI.create("http://localhost:8080/xyz")));
		Assert.assertEquals(3, fetcher.getFetchCount(URI.create("http://localhost:8080/xyz/1")));
		Assert.assertEquals(3, fetcher.getFetchCount(URI.create("http://localhost:8080/xyz/2")));

		Assert.assertEquals(2, fetcher.getFetchCount(URI.create("http://anotherhost/")));
		Assert.assertEquals(2, fetcher.getFetchCount(URI.create("http://anotherhost/somelink")));

		Assert.assertEquals(200, (int)status.statuses.get(URI.create("http://anotherhost/")));
		Assert.assertEquals(200, (int)status.statuses.get(URI.create("http://anotherhost/somelink")));
	}

	@Test
	public void testRunConcurrent() throws NoSuchAlgorithmException, KeyStoreException, KeyManagementException, InterruptedException {
		final MockRunConfig config = new MockRunConfig("--reset", "http://localhost:8080");
		final MockStatus status = new MockStatus(config);

		Set<URI> urls = new HashSet<>();
		for (int i = 0; i < 1500; i ++) {
			urls.add(URI.create("http://localhost:8080/" + randomString()));
		}

		LinkChecker c = new LinkChecker(
			config,
			status,
			new MockFetcher(0L, logger, getStubs(urls))
		);

		Assert.assertEquals(0, c.run());

		Assert.assertTrue(status.statuses.keySet().containsAll(urls));
		final Set<URI> copy = new HashSet<>(urls);
		copy.add(URI.create("http://localhost:8080/"));
		Assert.assertTrue(copy.containsAll(status.statuses.keySet()));
		Assert.assertEquals(urls.size() + 1, status.statuses.size());
		Assert.assertEquals(0, status.numPending());
	}

	private HashMap<String, Result> getStubs(Set<URI> urls) {
		return new HashMap<>() {{
			put(
				"http://localhost:8080/",
				new Result(
					URI.create("http://localhost:8080/"),
					200,
					new HashSet<>(urls),
					new HashSet<>(
						Set.of(
							"(invalid)"
						)
					)
				)
			);
			for (URI url : urls) {
				put(
					url.toString(),
					new Result(
						url,
						200,
						new HashSet<>(urls),
						new HashSet<>(Set.of(
							"(invalid)"
						))
					)
				);
			}
		}};
	}

	@Test
	public void testRunConcurrentWithRedisBackend() throws NoSuchAlgorithmException, KeyStoreException, KeyManagementException, InterruptedException, IOException {
		final MockRunConfig config = new MockRunConfig("--reset", "http://localhost:8080");
		try (Redis.Managed redis = redis()) {
			final Status status = config.createStatus(redis);
			Set<URI> urls = new HashSet<>();
			for (int i = 0; i < 300; i++) {
				urls.add(URI.create("http://localhost:8080/" + randomString()));
			}

			LinkChecker c = new LinkChecker(
				config,
				status,
				new MockFetcher(
					0L,
					logger,
					new HashMap<>() {{
						put(
							"http://localhost:8080/",
							new Fetcher.Result(
								URI.create("http://localhost:8080/"),
								200,
								urls,
								Set.of(
									"(invalid)"
								)
							)
						);
						int i = 0;
						for (URI url : urls) {
							put(
								url.toString(),
								new Fetcher.Result(
									url,
									200,
									urls,
									Set.of(
										"(invalid)"
									)
								)
							);
						}
					}}
				)
			);

			Assert.assertEquals(0, c.run());

			Assert.assertEquals(1 + urls.size(), status.statuses.size());
			Assert.assertEquals(1 + urls.size(), status.snapshotStatuses().size());
			Assert.assertEquals(0, status.numPending());
			// Working pages leave no referer sets behind.
			Assert.assertEquals(0, status.reverseLinks.size());
		}
	}

	@Test
	public void testResumeSkipsResolvedUrls() throws NoSuchAlgorithmException, KeyStoreException, KeyManagementException, InterruptedException {
		MockStatus previous = new MockStatus(new MockRunConfig());
		previous.urls.add(u("http://localhost:8080/"));
		previous.urls.add(u("http://localhost:8080/abc"));
		previous.statuses.put(u("http://localhost:8080/"), 200);

		MockRunConfig config = new MockRunConfig("--resume", "http://localhost:8080");
		MockStatus status = new MockStatus(config, previous);
		MockFetcher fetcher = new MockFetcher(0L, logger, new HashMap<>() {{
			put("http://localhost:8080/", page("http://localhost:8080/", 200, "http://localhost:8080/abc"));
			put("http://localhost:8080/abc", page("http://localhost:8080/abc", 200, "http://localhost:8080/", "http://localhost:8080/new"));
			put("http://localhost:8080/new", page("http://localhost:8080/new", 404));
		}});

		Assert.assertEquals(0, new LinkChecker(config, status, fetcher).run());

		Assert.assertEquals(0, fetcher.getFetchCount(u("http://localhost:8080/")));
		Assert.assertEquals(1, fetcher.getFetchCount(u("http://localhost:8080/abc")));
		Assert.assertEquals(1, fetcher.getFetchCount(u("http://localhost:8080/new")));
		Assert.assertEquals(3, status.statuses.size());
		Assert.assertEquals(404, (int) status.statuses.get(u("http://localhost:8080/new")));
	}

	@Test
	public void testMaxUrlsCapsTheQueue() throws NoSuchAlgorithmException, KeyStoreException, KeyManagementException, InterruptedException {
		final MockRunConfig config = new MockRunConfig("--reset", "--max-urls=100", "http://localhost:8080");
		final MockStatus status = new MockStatus(config);

		Set<URI> urls = new HashSet<>();
		for (int i = 0; i < 1500; i++) {
			urls.add(URI.create("http://localhost:8080/" + randomString()));
		}
		Assert.assertEquals(0, new LinkChecker(config, status, new MockFetcher(0L, logger, getStubs(urls))).run());

		Assert.assertEquals(100, status.urls.size());
		Assert.assertEquals(100, status.statuses.size());
		Assert.assertEquals(0, status.numPending());
	}

	@Test
	public void testMaxReferersCapsTheRefererSet() throws NoSuchAlgorithmException, KeyStoreException, KeyManagementException, InterruptedException {
		for (String[] args : new String[][]{{"--max-referers=5"}, {}}) {
			String[] all = new String[args.length + 3];
			all[0] = "--reset";
			all[1] = "--follow-from-local";
			all[2] = "http://localhost:8080";
			System.arraycopy(args, 0, all, 3, args.length);
			MockRunConfig config = new MockRunConfig(all);
			MockStatus status = new MockStatus(config);
			Map<String, Result> stubs = new HashMap<>();
			Set<String> pages = new HashSet<>();
			for (int i = 0; i < 30; i++) {
				pages.add("http://localhost:8080/page" + i);
			}
			stubs.put("http://localhost:8080/", page("http://localhost:8080/", 200, pages.toArray(new String[0])));
			for (String p : pages) {
				stubs.put(p, page(p, 200, "http://anotherhost/dead", "http://anotherhost/alive"));
			}
			stubs.put("http://anotherhost/dead", page("http://anotherhost/dead", 404));
			stubs.put("http://anotherhost/alive", page("http://anotherhost/alive", 200));

			Assert.assertEquals(0, new LinkChecker(config, status, new MockFetcher(0L, logger, stubs)).run());

			int expected = args.length == 0 ? RunConfig.DEFAULT_MAX_REFERERS : 5;
			Assert.assertEquals(expected, status.reverseLinks.get(u("http://anotherhost/dead")).size());
			Assert.assertTrue(pages.containsAll(status.reverseLinks.get(u("http://anotherhost/dead")).stream().map(URI::toString).collect(java.util.stream.Collectors.toSet())));
			Assert.assertFalse(status.reverseLinks.containsKey(u("http://anotherhost/alive")));
		}
	}

	@Test
	public void testIgnoredLinksLeaveNoTrace() throws NoSuchAlgorithmException, KeyStoreException, KeyManagementException, InterruptedException {
		MockRunConfig config = new MockRunConfig("--reset", "--follow-from-local", "--ignore=https?://doi\\.org/.*", "http://localhost:8080");
		MockStatus status = new MockStatus(config);
		MockFetcher fetcher = new MockFetcher(0L, logger, new HashMap<>() {{
			put("http://localhost:8080/", page("http://localhost:8080/", 200, "https://doi.org/10.1/x", "http://anotherhost/ok"));
			put("http://anotherhost/ok", page("http://anotherhost/ok", 200));
		}});

		Assert.assertEquals(0, new LinkChecker(config, status, fetcher).run());

		Assert.assertEquals(0, fetcher.getFetchCount(u("https://doi.org/10.1/x")));
		Assert.assertFalse(status.urls.contains(u("https://doi.org/10.1/x")));
		Assert.assertFalse(status.reverseLinks.containsKey(u("https://doi.org/10.1/x")));
		Assert.assertEquals(2, status.statuses.size());
	}

	@Test
	public void testAFetchThatDiesIsCountedAndLeavesTheUrlUnresolved() throws NoSuchAlgorithmException, KeyStoreException, KeyManagementException, InterruptedException {
		MockRunConfig config = new MockRunConfig("--reset", "http://localhost:8080");
		MockStatus status = new MockStatus(config);
		MockFetcher fetcher = new MockFetcher(0L, logger, new HashMap<>() {{
			put("http://localhost:8080/", page("http://localhost:8080/", 200, "http://localhost:8080/boom", "http://localhost:8080/fine"));
			put("http://localhost:8080/fine", page("http://localhost:8080/fine", 200));
		}});

		Assert.assertEquals(1, new LinkChecker(config, status, fetcher).run());

		Assert.assertEquals(2, status.statuses.size());
		Assert.assertEquals(1, status.numPending());
		Assert.assertFalse(status.statuses.containsKey(u("http://localhost:8080/boom")));
	}

	@Test
	public void testRedirectLocationIsRecorded() throws NoSuchAlgorithmException, KeyStoreException, KeyManagementException, InterruptedException {
		MockRunConfig config = new MockRunConfig("--reset", "--follow-from-local", "http://localhost:8080");
		MockStatus status = new MockStatus(config);
		MockFetcher fetcher = new MockFetcher(0L, logger, new HashMap<>() {{
			put("http://localhost:8080/", page("http://localhost:8080/", 200, "http://anotherhost/old"));
			put("http://anotherhost/old", new Result(u("http://anotherhost/old"), 301, null, null, "https://anotherhost/new"));
		}});

		Assert.assertEquals(0, new LinkChecker(config, status, fetcher).run());

		Assert.assertEquals(301, (int) status.statuses.get(u("http://anotherhost/old")));
		Assert.assertEquals("https://anotherhost/new", status.redirects.get(u("http://anotherhost/old")));
		// A redirect is reportable, so its referers are kept.
		Assert.assertEquals(Set.of(u("http://localhost:8080/")), new HashSet<>(status.reverseLinks.get(u("http://anotherhost/old"))));
	}

	@Test
	public void testRedisBackendReferersAndCap() throws NoSuchAlgorithmException, KeyStoreException, KeyManagementException, InterruptedException, IOException {
		try (Redis.Managed redis = redis()) {
			MockRunConfig config = new MockRunConfig("--reset", "--report", "--follow-from-local", "--max-referers=3", "--redis-prefix=linkchecker-test", "http://localhost:8080");
			// A leftover of the SerializedMappedSet layout must go on reset.
			redis.call("SADD", "linkchecker-test.reverseLinks_keys", "http://stale/");
			redis.call("SADD", "linkchecker-test.reverseLinks:http://stale/", "http://localhost:8080/");
			Status status = config.createStatus(redis);
			Assert.assertEquals(0L, (long) redis.call("EXISTS", "linkchecker-test.reverseLinks_keys"));
			Assert.assertEquals(0L, (long) redis.call("EXISTS", "linkchecker-test.reverseLinks:http://stale/"));

			Map<String, Result> stubs = new HashMap<>();
			String[] pages = new String[10];
			for (int i = 0; i < pages.length; i++) {
				pages[i] = "http://localhost:8080/page" + i;
				stubs.put(pages[i], page(pages[i], 200, "http://anotherhost/dead", "http://anotherhost/alive", "http://anotherhost/old"));
			}
			stubs.put("http://localhost:8080/", page("http://localhost:8080/", 200, pages));
			stubs.put("http://anotherhost/dead", page("http://anotherhost/dead", 404));
			stubs.put("http://anotherhost/alive", page("http://anotherhost/alive", 200));
			stubs.put("http://anotherhost/old", new Result(u("http://anotherhost/old"), 302, null, null, "http://anotherhost/alive"));

			LinkChecker c = new LinkChecker(config, status, new MockFetcher(0L, logger, stubs));
			Assert.assertEquals(0, c.run());

			Assert.assertEquals(14, status.statuses.size());
			Assert.assertEquals("404", new String((byte[]) redis.call("HGET", "linkchecker-test.statuses", "http://anotherhost/dead")));
			Assert.assertEquals(3, status.reverseLinks.get(u("http://anotherhost/dead")).size());
			Assert.assertEquals(3, status.reverseLinks.get(u("http://anotherhost/old")).size());
			Assert.assertFalse(status.reverseLinks.containsKey(u("http://anotherhost/alive")));
			Assert.assertFalse(status.reverseLinks.containsKey(u("http://localhost:8080/page1")));
			Assert.assertEquals(Set.of(u("http://anotherhost/dead"), u("http://anotherhost/old")), status.reverseLinks.keySet());
			Assert.assertEquals("http://anotherhost/alive", status.redirects.get(u("http://anotherhost/old")));

			config.report(redis, c);
			Assert.assertEquals("404", new String((byte[]) redis.call("HGET", "linkchecker-test.report.statuses", "http://anotherhost/dead")));
			Assert.assertEquals("302", new String((byte[]) redis.call("HGET", "linkchecker-test.report.statuses", "http://anotherhost/old")));
			Assert.assertNull(redis.call("HGET", "linkchecker-test.report.statuses", "http://anotherhost/alive"));
			Assert.assertEquals(3, new String((byte[]) redis.call("HGET", "linkchecker-test.report.referers", "http://anotherhost/dead")).split("\n").length);

			for (String key : new String[]{"statuses", "urls", "redirects", "report.statuses", "report.referers", "report.invalid"}) {
				redis.call("DEL", "linkchecker-test." + key);
			}
			status.reverseLinks.clear();
			status.invalidUrls.clear();
		}
	}

	/** A fetcher that answers a URL from {@code later} from its second fetch on. */
	private static MockFetcher changing(Map<String, Result> first, Map<String, Result> later) {
		return new MockFetcher(0L, logger, first) {
			@Override
			public Result fetch(CloseableHttpClient httpClient, URI url) {
				Result result = super.fetch(httpClient, url);
				return getFetchCount(url) > 1 && later.containsKey(url.toString()) ? later.get(url.toString()) : result;
			}
		};
	}

	@Test
	public void testRecheckKeepsTheStatusOfFailuresThatPass() throws NoSuchAlgorithmException, KeyStoreException, KeyManagementException, InterruptedException {
		MockRunConfig config = new MockRunConfig("--reset", "--follow-from-local", "--recheck-delay=1", "http://localhost:8080");
		MockStatus status = new MockStatus(config);
		MockFetcher fetcher = changing(
			new HashMap<>() {{
				put("http://localhost:8080/", page("http://localhost:8080/", 200,
					"http://anotherhost/blocked", "http://anotherhost/throttled", "http://anotherhost/down", "http://anotherhost/gone"));
				put("http://anotherhost/blocked", page("http://anotherhost/blocked", 403));
				put("http://anotherhost/throttled", page("http://anotherhost/throttled", 429));
				put("http://anotherhost/down", page("http://anotherhost/down", 0));
				put("http://anotherhost/gone", page("http://anotherhost/gone", 404));
			}},
			new HashMap<>() {{
				put("http://anotherhost/blocked", page("http://anotherhost/blocked", 200));
				put("http://anotherhost/down", page("http://anotherhost/down", 503));
			}}
		);

		Assert.assertEquals(0, new LinkChecker(config, status, fetcher).run());

		Assert.assertEquals(200, (int) status.statuses.get(u("http://anotherhost/blocked")));
		Assert.assertFalse(status.reverseLinks.containsKey(u("http://anotherhost/blocked")));
		Assert.assertEquals(429, (int) status.statuses.get(u("http://anotherhost/throttled")));
		Assert.assertEquals(0, (int) status.statuses.get(u("http://anotherhost/down")));
		Assert.assertEquals(Set.of(u("http://localhost:8080/")), status.reverseLinks.get(u("http://anotherhost/down")));
		Assert.assertEquals(404, (int) status.statuses.get(u("http://anotherhost/gone")));
		Assert.assertEquals(2, fetcher.getFetchCount(u("http://anotherhost/blocked")));
		Assert.assertEquals(2, fetcher.getFetchCount(u("http://anotherhost/throttled")));
		Assert.assertEquals(2, fetcher.getFetchCount(u("http://anotherhost/down")));
		Assert.assertEquals(1, fetcher.getFetchCount(u("http://anotherhost/gone")));
		Assert.assertEquals(1, fetcher.getFetchCount(u("http://localhost:8080/")));
	}

	@Test
	public void testRecheckCrawlsTheLinksOfALocalPageThatPasses() throws NoSuchAlgorithmException, KeyStoreException, KeyManagementException, InterruptedException {
		MockRunConfig config = new MockRunConfig("--reset", "--recheck-delay=1", "http://localhost:8080");
		MockStatus status = new MockStatus(config);
		MockFetcher fetcher = changing(
			new HashMap<>() {{
				put("http://localhost:8080/", page("http://localhost:8080/", 200, "http://localhost:8080/a"));
				put("http://localhost:8080/a", page("http://localhost:8080/a", 502));
				put("http://localhost:8080/b", page("http://localhost:8080/b", 200));
			}},
			new HashMap<>() {{
				put("http://localhost:8080/a", page("http://localhost:8080/a", 200, "http://localhost:8080/", "http://localhost:8080/b"));
			}}
		);

		Assert.assertEquals(0, new LinkChecker(config, status, fetcher).run());

		Assert.assertEquals(200, (int) status.statuses.get(u("http://localhost:8080/a")));
		Assert.assertEquals(200, (int) status.statuses.get(u("http://localhost:8080/b")));
		Assert.assertEquals(1, fetcher.getFetchCount(u("http://localhost:8080/")));
		Assert.assertEquals(0, status.numPending());
	}

	@Test
	public void testNoRecheckByDefault() throws NoSuchAlgorithmException, KeyStoreException, KeyManagementException, InterruptedException {
		MockRunConfig config = new MockRunConfig("--reset", "--follow-from-local", "http://localhost:8080");
		MockStatus status = new MockStatus(config);
		MockFetcher fetcher = changing(
			new HashMap<>() {{
				put("http://localhost:8080/", page("http://localhost:8080/", 200, "http://anotherhost/blocked"));
				put("http://anotherhost/blocked", page("http://anotherhost/blocked", 403));
			}},
			new HashMap<>() {{
				put("http://anotherhost/blocked", page("http://anotherhost/blocked", 200));
			}}
		);

		Assert.assertEquals(0, new LinkChecker(config, status, fetcher).run());

		Assert.assertEquals(403, (int) status.statuses.get(u("http://anotherhost/blocked")));
		Assert.assertEquals(1, fetcher.getFetchCount(u("http://anotherhost/blocked")));
	}

	@Test
	public void testExternalReferersKeepsTheReferersOfWorkingExternalLinks() throws NoSuchAlgorithmException, KeyStoreException, KeyManagementException, InterruptedException {
		for (boolean keep : new boolean[]{false, true}) {
			MockRunConfig config = keep
				? new MockRunConfig("--reset", "--follow-from-local", "--max-referers=3", "--external-referers", "http://localhost:8080")
				: new MockRunConfig("--reset", "--follow-from-local", "--max-referers=3", "http://localhost:8080");
			MockStatus status = new MockStatus(config);
			Map<String, Result> stubs = new HashMap<>();
			String[] pages = new String[5];
			for (int i = 0; i < pages.length; i++) {
				pages[i] = "http://localhost:8080/page" + i;
				stubs.put(pages[i], page(pages[i], 200, "http://anotherhost/alive", "http://localhost:8080/about"));
			}
			stubs.put("http://localhost:8080/", page("http://localhost:8080/", 200, pages));
			stubs.put("http://localhost:8080/about", page("http://localhost:8080/about", 200));
			stubs.put("http://anotherhost/alive", page("http://anotherhost/alive", 200));

			Assert.assertEquals(0, new LinkChecker(config, status, new MockFetcher(0L, logger, stubs)).run());

			Assert.assertEquals(keep ? 3 : 0, status.reverseLinks.get(u("http://anotherhost/alive")).size());
			Assert.assertFalse("a working local page keeps no referers", status.reverseLinks.containsKey(u("http://localhost:8080/about")));
		}
	}

	@Test
	public void testReasonIsKeptWithTheStatusOfItsFetch() throws NoSuchAlgorithmException, KeyStoreException, KeyManagementException, InterruptedException {
		MockRunConfig config = new MockRunConfig("--reset", "--follow-from-local", "--recheck-delay=1", "http://localhost:8080");
		MockStatus status = new MockStatus(config);
		MockFetcher fetcher = changing(
			new HashMap<>() {{
				put("http://localhost:8080/", page("http://localhost:8080/", 200,
					"https://anotherhost/expired", "https://anotherhost/challenge", "https://anotherhost/passes", "https://anotherhost/blocked"));
				put("https://anotherhost/expired", new Result(u("https://anotherhost/expired"), 0, null, null, null, Fetcher.REASON_CERTIFICATE));
				put("https://anotherhost/challenge", new Result(u("https://anotherhost/challenge"), 403, null, null, null, Fetcher.REASON_BOT_CHECK));
				put("https://anotherhost/passes", new Result(u("https://anotherhost/passes"), 503, null, null, null, Fetcher.REASON_BOT_CHECK));
				put("https://anotherhost/blocked", page("https://anotherhost/blocked", 403));
			}},
			new HashMap<>() {{
				put("https://anotherhost/passes", page("https://anotherhost/passes", 200));
			}}
		);

		Assert.assertEquals(0, new LinkChecker(config, status, fetcher).run());

		Assert.assertEquals(Map.of(
			u("https://anotherhost/expired"), Fetcher.REASON_CERTIFICATE,
			u("https://anotherhost/challenge"), Fetcher.REASON_BOT_CHECK
		), new HashMap<>(status.reasons));
		Assert.assertEquals(200, (int) status.statuses.get(u("https://anotherhost/passes")));
	}

	@Test
	public void testRedisReportWritesExternalReferersAndReasons() throws NoSuchAlgorithmException, KeyStoreException, KeyManagementException, InterruptedException, IOException {
		try (Redis.Managed redis = redis()) {
			MockRunConfig config = new MockRunConfig("--reset", "--report", "--follow-from-local", "--external-referers", "--redis-prefix=linkchecker-test", "http://localhost:8080");
			Status status = config.createStatus(redis);
			Map<String, Result> stubs = new HashMap<>();
			stubs.put("http://localhost:8080/", page("http://localhost:8080/", 200, "http://localhost:8080/a", "http://localhost:8080/b"));
			for (String p : new String[]{"http://localhost:8080/a", "http://localhost:8080/b"}) {
				stubs.put(p, page(p, 200, "http://anotherhost/alive", "https://anotherhost/expired", "https://anotherhost/challenge"));
			}
			stubs.put("http://anotherhost/alive", page("http://anotherhost/alive", 200));
			stubs.put("https://anotherhost/expired", new Result(u("https://anotherhost/expired"), 0, null, null, null, Fetcher.REASON_CERTIFICATE));
			stubs.put("https://anotherhost/challenge", new Result(u("https://anotherhost/challenge"), 403, null, null, null, Fetcher.REASON_BOT_CHECK));

			LinkChecker c = new LinkChecker(config, status, new MockFetcher(0L, logger, stubs));
			Assert.assertEquals(0, c.run());
			config.report(redis, c);

			Assert.assertNull("a working link is not in the report's statuses", redis.call("HGET", "linkchecker-test.report.statuses", "http://anotherhost/alive"));
			Assert.assertEquals(
				Set.of("http://localhost:8080/a", "http://localhost:8080/b"),
				Set.of(new String((byte[]) redis.call("HGET", "linkchecker-test.report.referers", "http://anotherhost/alive")).split("\n"))
			);
			Assert.assertNull("a working local page has no referers", redis.call("HGET", "linkchecker-test.report.referers", "http://localhost:8080/a"));
			Assert.assertEquals("certificate", new String((byte[]) redis.call("HGET", "linkchecker-test.report.reasons", "https://anotherhost/expired")));
			Assert.assertEquals("bot-check", new String((byte[]) redis.call("HGET", "linkchecker-test.report.reasons", "https://anotherhost/challenge")));
			Assert.assertEquals(2L, (long) redis.call("HLEN", "linkchecker-test.report.reasons"));

			for (String key : new String[]{"statuses", "urls", "redirects", "reasons", "report.statuses", "report.referers", "report.invalid", "report.reasons"}) {
				redis.call("DEL", "linkchecker-test." + key);
			}
			status.reverseLinks.clear();
			status.invalidUrls.clear();
		}
	}

	private static final Random random = new Random();
	private String randomString() {
		int leftLimit = 97; // letter 'a'
		int rightLimit = 122; // letter 'z'
		int targetStringLength = 10;
		return random.ints(leftLimit, rightLimit + 1)
			.limit(targetStringLength)
			.collect(StringBuilder::new, StringBuilder::appendCodePoint, StringBuilder::append)
			.toString();
	}
}
