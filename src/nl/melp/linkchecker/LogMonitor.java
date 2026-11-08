package nl.melp.linkchecker;

import org.slf4j.Logger;

public class LogMonitor {
	private final Logger logger;
	private final long startTimeMs;
	private final Status status;

	public LogMonitor(Logger logger, Status status) {
		this.startTimeMs = System.currentTimeMillis();

		this.logger = logger;
		this.status = status;
	}

	public void log() {
		try {
			long dt = (System.currentTimeMillis() - startTimeMs) / 1000;
			int size = status.numChecked();
			int queued = status.numQueueud();

			Runtime rt = Runtime.getRuntime();
			long memMax = rt.maxMemory();
			long memUsed = rt.totalMemory() - rt.freeMemory();
			float memUsagePct = (float) memUsed / (float) (memMax / 100);
			if (memUsagePct > 95) {
				logger.warn("Heap is nearly full. Consider a larger -Xmx, or a smaller crawl (--max-urls)");
			}

			logger.info(
				String.format(
					"[%.1f%%] (%d of %d remaining); (run time %ds, avg %d/s, heap: %d MB of %d MB (%.2f%%))",
					queued == 0 ? 100f : ((float) size / queued) * 100,
					status.numPending(),
					queued,
					dt,
					size / (dt > 0 ? dt : 1),
					memUsed / 1024 / 1024,
					memMax / 1024 / 1024,
					memUsagePct
				)
			);
		} catch (Exception e) {
			logger.warn("Progress report failed: " + e, e);
		}
	}
}
