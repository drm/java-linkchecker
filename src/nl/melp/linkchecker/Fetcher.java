package nl.melp.linkchecker;

import nl.melp.linkchecker.URIResolver.InvalidURIException;
import org.apache.http.Header;
import org.apache.http.HttpEntity;
import org.apache.http.client.config.RequestConfig;
import org.apache.http.client.methods.CloseableHttpResponse;
import org.apache.http.client.methods.HttpGet;
import org.apache.http.impl.client.CloseableHttpClient;
import org.slf4j.Logger;

import javax.net.ssl.SSLException;
import javax.net.ssl.SSLPeerUnverifiedException;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.cert.CertPathBuilderException;
import java.security.cert.CertPathValidatorException;
import java.security.cert.CertificateException;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

public class Fetcher {
	private static final int timeout = 30;
	public static final String DEFAULT_USER_AGENT = "java-linkchecker (+https://github.com/drm/java-linkchecker)";

	/** No response because the server's certificate was refused: expired, self-signed, or for another host. */
	public static final String REASON_CERTIFICATE = "certificate";
	/** A 403, 429 or 503 that is a bot-check page (Cloudflare "Just a moment...", a captcha and the like). */
	public static final String REASON_BOT_CHECK = "bot-check";

	/** How much of a 403, 429 or 503 body is read to recognise a bot-check page. */
	private static final int BOT_CHECK_PEEK_BYTES = 32 * 1024;
	private static final List<String> BOT_CHECK_MARKERS = List.of(
		"<title>just a moment...</title>",
		"_cf_chl_opt",
		"/orchestrate/chl_page/",
		"/orchestrate/managed/",
		"/orchestrate/captcha/",
		"/orchestrate/jsch/",
		"cf-turnstile",
		"attention required! | cloudflare",
		"captcha-delivery.com",
		"_incapsula_resource",
		"px-captcha",
		"sucuri_cloudproxy_js",
		"awswafintegration",
		"errors.edgesuite.net",
		"checking your browser before accessing"
	);

	private static final RequestConfig requestConfig = RequestConfig.custom()
		.setConnectTimeout(timeout * 1000)
		.setConnectionRequestTimeout(timeout * 1000)
		.setSocketTimeout(timeout * 1000)
		.build();

	public static class Result {
		private final URI uri;
		private final int statusCode;
		private final Set<URI> referredLinks;
		private final Set<String> invalidLinks;
		private final String redirectLocation;
		private final String reason;

		public Result(URI uri, int statusCode, Set<URI> referredLinks, Set<String> invalidLinks) {
			this(uri, statusCode, referredLinks, invalidLinks, null);
		}

		public Result(URI uri, int statusCode, Set<URI> referredLinks, Set<String> invalidLinks, String redirectLocation) {
			this(uri, statusCode, referredLinks, invalidLinks, redirectLocation, null);
		}

		public Result(URI uri, int statusCode, Set<URI> referredLinks, Set<String> invalidLinks, String redirectLocation, String reason) {
			this.uri = uri;
			this.statusCode = statusCode;
			this.referredLinks = referredLinks;
			this.invalidLinks = invalidLinks;
			this.redirectLocation = redirectLocation;
			this.reason = reason;
		}

		public URI getUri() {
			return uri;
		}

		public int getStatusCode() {
			return statusCode;
		}

		public Set<URI> getReferredLinks() {
			return referredLinks;
		}

		public Set<String> getInvalidLinks() {
			return invalidLinks;
		}

		/** The absolute Location of a 3xx response, or null. */
		public String getRedirectLocation() {
			return redirectLocation;
		}

		/** {@link #REASON_CERTIFICATE}, {@link #REASON_BOT_CHECK} or null. */
		public String getReason() {
			return reason;
		}
	}

	private final Logger logger;
	private final RunConfig config;
	private final Extractor extractor;
	private final URIResolver resolver;

	public Fetcher(Logger logger, RunConfig config, Extractor extractor, URIResolver resolver) {
		this.logger = logger;
		this.config = config;
		this.extractor = extractor;
		this.resolver = resolver;
	}

	public Result fetch(CloseableHttpClient httpClient, URI url) {
		var request = new HttpGet(url);
		request.setConfig(requestConfig);
		request.setHeader("User-Agent", config.getUserAgent());
		try (CloseableHttpResponse response = httpClient.execute(request)) {
			int statusCode = response.getStatusLine().getStatusCode();

			logger.trace("Got status " + statusCode + " at " + url);

			String location = null;
			Header locationHeader = response.getFirstHeader("Location");
			if (LinkChecker.isRedirectStatus(statusCode) && locationHeader != null) {
				location = absolute(url, locationHeader.getValue());
			}

			HttpEntity responseEntity = response.getEntity();
			String reason = isBotCheck(statusCode, response, responseEntity) ? REASON_BOT_CHECK : null;
			Set<URI> links = new LinkedHashSet<>();
			Set<String> invalidLinks = new LinkedHashSet<>();

			if (config.shouldExtractLinks(url)) {
				for (String link : extractor.extract(url, statusCode, response, responseEntity)) {
					try {
						final URI target = resolver.resolveUri(url, link);
						if (target != null) {
							links.add(target);
						}
					} catch (InvalidURIException e) {
						invalidLinks.add(link);
					}
				}
			}
			return new Result(url, statusCode, links, invalidLinks, location, reason);
		} catch (IOException e) {
			logger.info("GET {} failed: {}", url, e.toString());
			return new Result(url, 0, null, null, null, isCertificateError(e) ? REASON_CERTIFICATE : null);
		}
	}

	static boolean isCertificateError(IOException e) {
		if (e instanceof SSLPeerUnverifiedException) {
			return true;
		}
		if (!(e instanceof SSLException)) {
			return false;
		}
		for (Throwable t = e; t != null; t = t.getCause()) {
			if (t instanceof CertificateException || t instanceof CertPathValidatorException || t instanceof CertPathBuilderException) {
				return true;
			}
		}
		return false;
	}

	static boolean isBotCheck(int statusCode, CloseableHttpResponse response, HttpEntity entity) {
		if (statusCode != 403 && statusCode != 429 && statusCode != 503) {
			return false;
		}
		Header mitigated = response.getFirstHeader("cf-mitigated");
		if (mitigated != null && "challenge".equalsIgnoreCase(mitigated.getValue().trim())) {
			return true;
		}
		if (response.getFirstHeader("x-amzn-waf-action") != null) {
			return true;
		}
		if (entity == null) {
			return false;
		}
		String head;
		try {
			// Not closed: closing would drain the rest of the body; closing the response drops the connection instead.
			InputStream in = entity.getContent();
			head = new String(in.readNBytes(BOT_CHECK_PEEK_BYTES), StandardCharsets.ISO_8859_1).toLowerCase(Locale.ROOT);
		} catch (IOException e) {
			return false;
		}
		for (String marker : BOT_CHECK_MARKERS) {
			if (head.contains(marker)) {
				return true;
			}
		}
		return false;
	}

	private static String absolute(URI context, String location) {
		try {
			return context.resolve(location.trim()).toString();
		} catch (IllegalArgumentException e) {
			return location;
		}
	}
}
