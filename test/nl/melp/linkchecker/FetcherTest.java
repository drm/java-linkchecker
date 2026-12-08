package nl.melp.linkchecker;

import com.sun.net.httpserver.HttpServer;
import org.apache.http.impl.client.CloseableHttpClient;
import org.junit.After;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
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
		server.start();
	}

	@After
	public void stop() {
		server.stop(0);
	}

	private int fetch(String... args) throws Exception {
		RunConfig config = new RunConfig(logger, args);
		Fetcher fetcher = new Fetcher(logger, config, new HtmlExtractor(logger), new URIResolver(logger));
		try (CloseableHttpClient client = config.createHttpClient()) {
			return fetcher.fetch(client, URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/")).getStatusCode();
		}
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
