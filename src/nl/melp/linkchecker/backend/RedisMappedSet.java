package nl.melp.linkchecker.backend;

import nl.melp.redis.Redis;
import nl.melp.redis.collections.ISerializer;
import nl.melp.redis.collections.SerializedSet;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * A map of sets, each set stored at its own redis key "prefix:key". Nothing is cached on the heap and no key
 * index is kept: the key set is found by SCAN when asked for, which only reporting and rechecking do.
 */
public class RedisMappedSet<K, V> implements Map<K, Set<V>> {
	private final Redis redis;
	private final String prefix;
	private final ISerializer<K> keySerializer;
	private final ISerializer<V> valueSerializer;

	public RedisMappedSet(ISerializer<K> keySerializer, ISerializer<V> valueSerializer, Redis redis, String prefix) {
		this.redis = redis;
		this.prefix = prefix;
		this.keySerializer = keySerializer;
		this.valueSerializer = valueSerializer;
	}

	public String memberKey(K key) {
		return prefix + ":" + new String(keySerializer.serialize(key));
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

	private String scanPattern() {
		StringBuilder pattern = new StringBuilder();
		for (char c : (prefix + ":").toCharArray()) {
			if ("*?[]\\".indexOf(c) >= 0) {
				pattern.append('\\');
			}
			pattern.append(c);
		}
		return pattern.append('*').toString();
	}

	private List<byte[]> scanKeys() {
		List<byte[]> keys = new ArrayList<>();
		String cursor = "0";
		do {
			List<Object> result = call("SCAN", cursor, "MATCH", scanPattern(), "COUNT", "1000");
			cursor = new String((byte[]) result.get(0));
			@SuppressWarnings("unchecked")
			List<byte[]> page = (List<byte[]>) result.get(1);
			keys.addAll(page);
		} while (!cursor.equals("0"));
		return keys;
	}

	@Override
	public int size() {
		return scanKeys().size();
	}

	@Override
	public boolean isEmpty() {
		return size() == 0;
	}

	@Override
	@SuppressWarnings("unchecked")
	public boolean containsKey(Object o) {
		return this.<Long>call("EXISTS", memberKey((K) o)) > 0;
	}

	@Override
	public boolean containsValue(Object o) {
		throw new UnsupportedOperationException();
	}

	@Override
	@SuppressWarnings("unchecked")
	public Set<V> get(Object o) {
		return new SerializedSet<>(valueSerializer, redis, memberKey((K) o));
	}

	@Override
	public Set<V> put(K k, Set<V> vs) {
		Set<V> set = get(k);
		set.clear();
		if (!vs.isEmpty()) {
			set.addAll(vs);
		}
		return set;
	}

	@Override
	@SuppressWarnings("unchecked")
	public Set<V> remove(Object o) {
		call("DEL", memberKey((K) o));
		return null;
	}

	@Override
	public void putAll(Map<? extends K, ? extends Set<V>> map) {
		map.forEach(this::put);
	}

	@Override
	public void clear() {
		List<byte[]> keys = scanKeys();
		for (int i = 0; i < keys.size(); i += 1000) {
			List<Object> args = new ArrayList<>();
			args.add("DEL");
			args.addAll(keys.subList(i, Math.min(keys.size(), i + 1000)));
			call(args.toArray());
		}
		// The key index that SerializedMappedSet kept for this prefix.
		call("DEL", prefix + "_keys");
	}

	@Override
	public Set<K> keySet() {
		int skip = prefix.length() + 1;
		Set<K> keys = new HashSet<>();
		for (byte[] key : scanKeys()) {
			byte[] member = new byte[key.length - skip];
			System.arraycopy(key, skip, member, 0, member.length);
			keys.add(keySerializer.deserialize(member));
		}
		return keys;
	}

	@Override
	public Collection<Set<V>> values() {
		throw new UnsupportedOperationException();
	}

	@Override
	public Set<Entry<K, Set<V>>> entrySet() {
		Set<Entry<K, Set<V>>> set = new HashSet<>();
		for (K k : keySet()) {
			set.add(new Entry<>() {
				@Override
				public K getKey() {
					return k;
				}

				@Override
				public Set<V> getValue() {
					return get(k);
				}

				@Override
				public Set<V> setValue(Set<V> o) {
					throw new UnsupportedOperationException();
				}
			});
		}
		return set;
	}
}
