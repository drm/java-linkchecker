package nl.melp.linkchecker;

import org.junit.Assert;
import org.junit.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.URI;
import java.security.KeyManagementException;
import java.security.KeyStoreException;
import java.security.NoSuchAlgorithmException;

public class RunConfigTest {
	private static Logger logger = LoggerFactory.getLogger(RunConfigTest.class);

	@Test
	public void testFlags() throws NoSuchAlgorithmException, KeyStoreException, KeyManagementException {
		RunConfig r = new RunConfig(logger, "http://localhost:8080");
		Assert.assertFalse(r.shouldFollowLinks(URI.create("http://localhost:8080"), URI.create("http://anotherhost")));
		Assert.assertTrue(r.shouldExtractLinks(URI.create("http://localhost:8080")));
	}

	@Test
	public void testDefaults() throws NoSuchAlgorithmException, KeyStoreException, KeyManagementException {
		RunConfig r = new RunConfig(logger, "http://localhost:8080");
		Assert.assertEquals(RunConfig.DEFAULT_THREADS, r.getNumThreads());
		Assert.assertEquals(0, r.getDelayMs());
		Assert.assertEquals(0, r.getMaxUrls());
		Assert.assertEquals(RunConfig.DEFAULT_MAX_REFERERS, r.getMaxReferers());
		Assert.assertEquals(0, r.getRedisDb());
		Assert.assertEquals("nl.melp.linkchecker.LinkChecker", r.getRedisPrefix());
		Assert.assertEquals("nl.melp.linkchecker.LinkChecker.statuses", r.prefixKeyName("statuses"));
		Assert.assertEquals(Fetcher.DEFAULT_USER_AGENT, r.getUserAgent());
		Assert.assertEquals(0, r.getRecheckDelay());
	}

	@Test
	public void testOptions() throws NoSuchAlgorithmException, KeyStoreException, KeyManagementException {
		RunConfig r = new RunConfig(logger, "--threads=5", "--delay-ms=20", "--max-urls=1000", "--max-referers=7", "--redis-db=3", "--redis-prefix=example.linkchecker", "http://localhost:8080");
		Assert.assertEquals(5, r.getNumThreads());
		Assert.assertEquals(20, r.getDelayMs());
		Assert.assertEquals(1000, r.getMaxUrls());
		Assert.assertEquals(7, r.getMaxReferers());
		Assert.assertEquals(3, r.getRedisDb());
		Assert.assertEquals("example.linkchecker.urls", r.prefixKeyName("urls"));
	}

	@Test
	public void testOptionValueMayContainEqualsSign() throws NoSuchAlgorithmException, KeyStoreException, KeyManagementException {
		RunConfig r = new RunConfig(logger, "--ignore=.*[?&]sort=.*", "http://localhost:8080");
		URI page = URI.create("http://localhost:8080/list");
		Assert.assertFalse(r.shouldFollowLinks(page, URI.create("http://localhost:8080/list?sort=date")));
		Assert.assertTrue(r.shouldFollowLinks(page, URI.create("http://localhost:8080/list?page=2")));
	}

	@Test
	public void testIgnoredAndExternalLinks() throws NoSuchAlgorithmException, KeyStoreException, KeyManagementException {
		URI page = URI.create("http://localhost:8080/article/1");
		RunConfig local = new RunConfig(logger, "--ignore=https?://(dx\\.)?doi\\.org/.*", "http://localhost:8080");
		Assert.assertFalse(local.shouldFollowLinks(page, URI.create("https://doi.org/10.1/x")));
		Assert.assertFalse(local.shouldFollowLinks(page, URI.create("https://example.org/")));
		Assert.assertTrue(local.shouldFollowLinks(page, URI.create("http://localhost:8080/article/2")));

		RunConfig fromLocal = new RunConfig(logger, "--follow-from-local", "--ignore=https?://(dx\\.)?doi\\.org/.*", "http://localhost:8080");
		Assert.assertFalse(fromLocal.shouldFollowLinks(page, URI.create("https://dx.doi.org/10.1/x")));
		Assert.assertTrue(fromLocal.shouldFollowLinks(page, URI.create("https://example.org/")));
		Assert.assertFalse(fromLocal.shouldFollowLinks(URI.create("https://example.org/"), URI.create("https://example.org/deeper")));
		Assert.assertFalse(fromLocal.shouldExtractLinks(URI.create("https://example.org/")));
	}

	@Test
	public void testUserAgentAndRecheckDelay() throws NoSuchAlgorithmException, KeyStoreException, KeyManagementException {
		RunConfig r = new RunConfig(logger, "--user-agent=ExampleChecker/1.0 (+https://example.org/; ops@example.org, weekly)", "--recheck-delay=300", "http://localhost:8080");
		Assert.assertEquals("ExampleChecker/1.0 (+https://example.org/; ops@example.org, weekly)", r.getUserAgent());
		Assert.assertEquals(300, r.getRecheckDelay());
	}
}
