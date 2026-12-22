package nl.melp.linkchecker;

import com.sun.net.httpserver.HttpServer;
import org.apache.http.impl.client.CloseableHttpClient;
import org.junit.After;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.net.ssl.SSLHandshakeException;
import javax.net.ssl.SSLPeerUnverifiedException;
import java.io.IOException;
import java.net.ConnectException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.cert.CertPathValidatorException;
import java.security.cert.CertificateException;
import java.util.concurrent.atomic.AtomicReference;

public class FetcherTest {
	private static final Logger logger = LoggerFactory.getLogger(FetcherTest.class);

	private HttpServer server;
	private final AtomicReference<String> userAgent = new AtomicReference<>();

	@Before
	public void serve() throws IOException {
		server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
		server.createContext("/", exchange -> {
			userAgent.set(exchange.getRequestHeaders().getFirst("User-Agent"));
			exchange.sendResponseHeaders(204, -1);
			exchange.close();
		});
		respond("/cf-header", 403, "cf-mitigated", "challenge", "<html><body>Forbidden</body></html>");
		respond("/cf-body", 503, null, null, "<!DOCTYPE html><html><head><title>Just a moment...</title></head><body></body></html>");
		respond("/cf-managed", 403, null, null, "<html><body><script src=\"/cdn-cgi/challenge-platform/h/g/orchestrate/managed/v1?ray=1\"></script></body></html>");
		respond("/captcha", 403, null, null, "<html><body><script src=\"https://ct.captcha-delivery.com/c.js\"></script></body></html>");
		respond("/plain-403", 403, null, null, "<html><body>Forbidden</body><script src=\"/cdn-cgi/challenge-platform/scripts/jsd/main.js\"></script></html>");
		respond("/not-found", 404, null, null, "<html><head><title>Just a moment...</title></head></html>");
		server.start();
	}

	@After
	public void stop() {
		server.stop(0);
	}

	private void respond(String path, int status, String header, String value, String body) {
		server.createContext(path, exchange -> {
			if (header != null) {
				exchange.getResponseHeaders().add(header, value);
			}
			byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
			exchange.sendResponseHeaders(status, bytes.length);
			exchange.getResponseBody().write(bytes);
			exchange.close();
		});
	}

	private Fetcher.Result fetchPath(String path, String... args) throws Exception {
		RunConfig config = new RunConfig(logger, args);
		Fetcher fetcher = new Fetcher(logger, config, new HtmlExtractor(logger), new URIResolver(logger));
		try (CloseableHttpClient client = config.createHttpClient()) {
			return fetcher.fetch(client, URI.create("http://127.0.0.1:" + server.getAddress().getPort() + path));
		}
	}

	private int fetch(String... args) throws Exception {
		return fetchPath("/", args).getStatusCode();
	}

	@Test
	public void testBotCheckPagesAreRecognised() throws Exception {
		Assert.assertEquals(Fetcher.REASON_BOT_CHECK, fetchPath("/cf-header").getReason());
		Assert.assertEquals(503, fetchPath("/cf-body").getStatusCode());
		Assert.assertEquals(Fetcher.REASON_BOT_CHECK, fetchPath("/cf-body").getReason());
		Assert.assertEquals(Fetcher.REASON_BOT_CHECK, fetchPath("/cf-managed").getReason());
		Assert.assertEquals(Fetcher.REASON_BOT_CHECK, fetchPath("/captcha").getReason());
		Assert.assertNull("the bot-detection beacon of an ordinary page is no challenge", fetchPath("/plain-403").getReason());
		Assert.assertNull("only a 403, 429 or 503 can be a bot check", fetchPath("/not-found").getReason());
		Assert.assertNull(fetchPath("/").getReason());
	}

	@Test
	public void testCertificateErrorsAreToldFromOtherFailures() {
		Assert.assertTrue(Fetcher.isCertificateError(new SSLPeerUnverifiedException("Certificate for <example.org> doesn't match any of the subject alternative names")));
		SSLHandshakeException expired = new SSLHandshakeException("PKIX path validation failed");
		expired.initCause(new CertificateException(new CertPathValidatorException("validity check failed")));
		Assert.assertTrue(Fetcher.isCertificateError(expired));
		Assert.assertFalse(Fetcher.isCertificateError(new SSLHandshakeException("Received fatal alert: handshake_failure")));
		Assert.assertFalse(Fetcher.isCertificateError(new ConnectException("Connection refused")));
	}

	@Test
	public void testDefaultUserAgent() throws Exception {
		Assert.assertEquals(204, fetch());
		Assert.assertEquals(Fetcher.DEFAULT_USER_AGENT, userAgent.get());
	}

	@Test
	public void testConfiguredUserAgent() throws Exception {
		Assert.assertEquals(204, fetch("--user-agent=ExampleChecker/1.0 (+https://example.org/; ops@example.org)"));
		Assert.assertEquals("ExampleChecker/1.0 (+https://example.org/; ops@example.org)", userAgent.get());
	}
}
