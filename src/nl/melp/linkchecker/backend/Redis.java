package nl.melp.linkchecker.backend;

import nl.melp.linkchecker.RunConfig;
import nl.melp.linkchecker.Status;
import nl.melp.redis.collections.ISerializer;
import nl.melp.redis.collections.SerializedHashMap;
import nl.melp.redis.collections.SerializedSortedSet;
import nl.melp.redis.collections.Serializers;
import org.slf4j.Logger;

import java.io.IOException;
import java.net.URI;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

public class Redis extends Status {
	private static class URISerializer implements ISerializer<URI> {
		ISerializer<String> innerSerializer = Serializers.of(String.class);

		@Override
		public byte[] serialize(URI uri) {
			return innerSerializer.serialize(uri.toString());
		}

		@Override
		public URI deserialize(byte[] bytes) {
			return URI.create(innerSerializer.deserialize(bytes));
		}
	}

	private static class StatusSerializer implements ISerializer<Integer> {
		@Override
		public byte[] serialize(Integer v) {
			return Integer.toString(v).getBytes();
		}

		@Override
		public Integer deserialize(byte[] bytes) {
			return bytes == null ? null : Integer.parseInt(new String(bytes));
		}
	}

	/** Unlike the library's StringSerializer, this one reads a missing hash field as null. */
	private static class NullableStringSerializer implements ISerializer<String> {
		@Override
		public byte[] serialize(String v) {
			return v.getBytes();
		}

		@Override
		public String deserialize(byte[] bytes) {
			return bytes == null ? null : new String(bytes);
		}
	}

	private static final URISerializer uriSerializer = new URISerializer();
	private static final StatusSerializer statusSerializer = new StatusSerializer();
	private static final NullableStringSerializer stringSerializer = new NullableStringSerializer();

	private final nl.melp.redis.Redis redis;
	private final String statusesKey;
	private final String urlsKey;
	private final RedisMappedSet<URI, URI> reverse;

	public Redis(nl.melp.redis.Redis redis, Logger logger, RunConfig config) {
		this(redis, logger, config, new RedisMappedSet<>(uriSerializer, uriSerializer, redis, config.prefixKeyName("reverseLinks")));
	}

	private Redis(nl.melp.redis.Redis redis, Logger logger, RunConfig config, RedisMappedSet<URI, URI> reverse) {
		super(
			logger,
			config,
			new SerializedHashMap<>(uriSerializer, statusSerializer, redis, config.prefixKeyName("statuses")),
			new SerializedSortedSet<>(uriSerializer, redis, config.prefixKeyName("urls")),
			reverse,
			new RedisMappedSet<>(uriSerializer, Serializers.of(String.class), redis, config.prefixKeyName("invalidUrls")),
			new SerializedHashMap<>(uriSerializer, stringSerializer, redis, config.prefixKeyName("redirects")),
			new SerializedHashMap<>(uriSerializer, stringSerializer, redis, config.prefixKeyName("reasons"))
		);
		this.redis = redis;
		this.reverse = reverse;
		this.statusesKey = config.prefixKeyName("statuses");
		this.urlsKey = config.prefixKeyName("urls");
		init();
	}

	private <T> T call(Object... args) {
		try {
			synchronized (redis) {
				return redis.call(args);
			}
		} catch (IOException e) {
			throw new UnsupportedOperationException(e);
		}
	}

	@Override
	public Map<URI, Integer> snapshotStatuses() {
		List<byte[]> flat = call("HGETALL", statusesKey);
		Map<URI, Integer> result = new HashMap<>();
		for (int i = 0; i + 1 < flat.size(); i += 2) {
			result.put(uriSerializer.deserialize(flat.get(i)), statusSerializer.deserialize(flat.get(i + 1)));
		}
		return result;
	}

	@Override
	protected Map<URI, Integer> knownStatuses(Collection<URI> links) {
		Map<URI, Integer> known = new HashMap<>();
		if (links.isEmpty()) {
			return known;
		}
		List<Object> args = new ArrayList<>();
		args.add("HMGET");
		args.add(statusesKey);
		for (URI link : links) {
			args.add(uriSerializer.serialize(link));
		}
		List<byte[]> values = call(args.toArray());
		int i = 0;
		for (URI link : links) {
			byte[] value = values.get(i++);
			if (value != null) {
				known.put(link, statusSerializer.deserialize(value));
			}
		}
		return known;
	}

	@Override
	protected int queue(List<URI> links) {
		if (links.isEmpty()) {
			return 0;
		}
		synchronized (redis) {
			int room = room(this.<Long>call("ZCARD", urlsKey).intValue());
			int n = Math.min(room, links.size());
			if (n == 0) {
				return links.size();
			}
			List<Object> args = new ArrayList<>();
			args.add("ZADD");
			args.add(urlsKey);
			args.add("NX");
			String score = Long.toString(System.nanoTime());
			for (URI link : links.subList(0, n)) {
				args.add(score);
				args.add(uriSerializer.serialize(link));
			}
			call(args.toArray());
			return links.size() - n;
		}
	}

	@Override
	protected void addReferers(URI page, List<URI> links) {
		if (links.isEmpty()) {
			return;
		}
		int max = config.getMaxReferers();
		String referer = page.toString();
		try {
			synchronized (redis) {
				nl.melp.redis.Redis.Pipeline sizes = redis.pipeline();
				for (URI link : links) {
					sizes.call("SCARD", reverse.memberKey(link));
				}
				List<Object> counts = sizes.read();
				nl.melp.redis.Redis.Pipeline adds = redis.pipeline();
				int n = 0;
				for (int i = 0; i < links.size(); i++) {
					if ((Long) counts.get(i) < max) {
						adds.call("SADD", reverse.memberKey(links.get(i)), referer);
						n++;
					}
				}
				if (n > 0) {
					adds.read();
				}
			}
		} catch (IOException e) {
			throw new UnsupportedOperationException(e);
		}
	}
}
