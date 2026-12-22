package nl.melp.linkchecker;

import nl.melp.linkchecker.Fetcher.Result;
import org.slf4j.Logger;

import java.net.URI;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

public class Status {
	private final Logger logger;
	public final Map<URI, Integer> statuses;
	public final Set<URI> urls;
	public final Map<URI, Set<URI>> reverseLinks;
	public final Map<URI, Set<String>> invalidUrls;
	public final Map<URI, String> redirects;
	public final Map<URI, String> reasons;
	protected final RunConfig config;
	private boolean capReached = false;

	public Status(Logger logger, RunConfig config, Map<URI, Integer> statuses, Set<URI> urls, Map<URI, Set<URI>> reverseLinks, Map<URI, Set<String>> invalidUrls, Map<URI, String> redirects, Map<URI, String> reasons) {
		this.config = config;
		this.logger = logger;
		this.statuses = statuses;
		this.urls = urls;
		this.reverseLinks = reverseLinks;
		this.invalidUrls = invalidUrls;
		this.redirects = redirects;
		this.reasons = reasons;
	}

	/** Applies --reset, --resume or --recheck to the stored state; a backend calls this once it is fully constructed. */
	protected void init() {
		Set<URI> startUrls = new HashSet<>();
		if (config.hasFlag("reset")) {
			clear();

			for (String arg : config.getArgs()) {
				URI uri = URI.create(arg);
				if (uri.getPath() == null || uri.getPath().equals("")) {
					uri = uri.resolve("/");
				}
				startUrls.add(uri);
			}
		} else if (!config.hasFlag("no-recheck") && (config.hasFlag("resume") || config.hasFlag("recheck"))) {
			if (config.hasFlag("recheck")) {
				this.urls.clear();

				Set<URI> resetStatus = new HashSet<>();
				snapshotStatuses().forEach((k, v) -> {
					if (LinkChecker.isErrorStatus(v)) {
						// recheck all pages that refer to this link:
						for (URI s : reverseLinks.get(k)) {
							System.out.printf("Link [%d %s] <-- %s [RECHECK]%n", v, k, s);
							startUrls.add(s);
						}
						resetStatus.add(k);
					}
				});
				resetStatus.forEach(statuses::remove);
				Set<URI> mentions = new HashSet<>();
				invalidUrls.forEach((k, v) -> {
					mentions.add(k);
					if (v.size() > 0) {
						startUrls.add(k);
					}
				});
				mentions.forEach(invalidUrls::remove);
			}
		}

		for (URI uri : startUrls) {
			this.statuses.remove(uri);
			this.urls.add(uri);
		}
		if (!config.hasFlag("resume")) {
			for (URI uri : this.urls) {
				this.statuses.remove(uri);
			}
		}
	}

	private void clear() {
		urls.clear();
		statuses.clear();
		reverseLinks.clear();
		invalidUrls.clear();
		redirects.clear();
		reasons.clear();
	}

	/** A copy of all statuses; backends override this with a bulk read. */
	public Map<URI, Integer> snapshotStatuses() {
		return new HashMap<>(statuses);
	}

	public void report(boolean all, Map<URI, Integer> statuses) {
		for (Map.Entry<URI, Set<String>> entry : invalidUrls.entrySet()) {
			System.out.printf("INVALID url ocurred at: %s - referred by following urls\n", entry.getKey());
			for (String url : invalidUrls.get(entry.getKey())) {
				System.out.printf(" + %s\n", url);
			}
		}

		int numErr = 0;
		int numRedirect = 0;
		int numSuccess = 0;
		for (Map.Entry<URI, Integer> r : statuses.entrySet()) {
			int code = r.getValue();
			if (LinkChecker.isReportable(code)) {
				String location = redirects.get(r.getKey());
				String reason = reasons.get(r.getKey());
				System.out.printf("[%d%s] at %s%s (referred by following urls:)\n", code, reason == null ? "" : " " + reason, r.getKey(), location == null ? "" : " => " + location);
				for (URI referredBy : reverseLinks.get(r.getKey())) {
					System.out.printf(" + %s\n", referredBy);
				}
				if (LinkChecker.isErrorStatus(code)) {
					numErr++;
				} else {
					numRedirect++;
				}
			} else {
				if (all) {
					System.out.printf("[OK] at %s%n", r.getKey());
				}
				numSuccess++;
			}
		}
		System.out.printf(
			"Success: %d, Redirects: %d, Errors: %d, Invalids: %d%n",
			numSuccess,
			numRedirect,
			numErr,
			invalidUrls.size()
		);

		System.out.printf("Total number of resolved statuses: %d%n", statuses.size());
	}

	public int numChecked() {
		return statuses.size();
	}

	public int numPending() {
		return urls.size() - statuses.size();
	}

	public int numQueueud() {
		return urls.size();
	}

	public synchronized void add(Result fetched) {
		URI page = fetched.getUri();
		int code = fetched.getStatusCode();
		statuses.put(page, code);
		if (!LinkChecker.isReportable(code) && !keepsReferers(page)) {
			reverseLinks.remove(page);
		}
		if (fetched.getReason() != null) {
			reasons.put(page, fetched.getReason());
		} else if (LinkChecker.isReportable(code)) {
			reasons.remove(page);
		}
		if (fetched.getRedirectLocation() != null) {
			redirects.put(page, fetched.getRedirectLocation());
		}
		if (code <= 0) {
			return;
		}
		invalidUrls.remove(page);

		if (fetched.getInvalidLinks() != null && !fetched.getInvalidLinks().isEmpty()) {
			invalidUrls.get(page).addAll(fetched.getInvalidLinks());
		}
		if (fetched.getReferredLinks() == null) {
			return;
		}

		List<URI> candidates = new ArrayList<>();
		for (URI link : fetched.getReferredLinks()) {
			if (link != null && config.shouldFollowLinks(page, link)) {
				candidates.add(link);
			}
		}
		Map<URI, Integer> known = knownStatuses(candidates);
		List<URI> toQueue = new ArrayList<>();
		List<URI> toRefer = new ArrayList<>();
		for (URI link : candidates) {
			Integer status = known.get(link);
			if (status != null && !LinkChecker.isReportable(status) && !keepsReferers(link)) {
				continue;
			}
			if (status == null) {
				toQueue.add(link);
			}
			toRefer.add(link);
		}
		queue(toQueue);
		addReferers(page, toRefer);
	}

	/** Broken and redirected links keep their referers; with --external-referers, every external link does. */
	public boolean keepsReferers(URI link) {
		return config.keepsExternalReferers() && !config.isLocal(link);
	}

	protected Map<URI, Integer> knownStatuses(Collection<URI> links) {
		Map<URI, Integer> known = new HashMap<>();
		for (URI link : links) {
			Integer status = statuses.get(link);
			if (status != null) {
				known.put(link, status);
			}
		}
		return known;
	}

	/** Returns how many were dropped because of --max-urls. */
	protected int queue(List<URI> links) {
		if (links.isEmpty()) {
			return 0;
		}
		int room = room(urls.size());
		int i = 0;
		for (; i < links.size() && i < room; i++) {
			urls.add(links.get(i));
		}
		return links.size() - i;
	}

	protected int room(int queued) {
		int max = config.getMaxUrls();
		if (max <= 0) {
			return Integer.MAX_VALUE;
		}
		int room = Math.max(0, max - queued);
		if (room == 0 && !capReached) {
			capReached = true;
			logger.warn("--max-urls=" + max + " reached; further links are not queued");
		}
		return room;
	}

	protected void addReferers(URI page, List<URI> links) {
		int max = config.getMaxReferers();
		for (URI link : links) {
			Set<URI> referers = reverseLinks.get(link);
			if (referers.size() < max) {
				referers.add(page);
			}
		}
	}
}
