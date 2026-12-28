package com.springboard.redis.queue;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.redisson.api.RScript;
import org.redisson.api.RedissonClient;
import org.redisson.api.options.OptionalOptions;
import org.redisson.client.RedisException;
import org.redisson.client.codec.StringCodec;

/**
 * Loads the bundled Lua scripts and evaluates them via Redisson's {@link RScript}. Uses
 * {@code EVALSHA} with a transparent {@code NOSCRIPT} fallback that reloads and retries.
 * All keys/args are treated as strings ({@link StringCodec}).
 *
 * <p>The scripts live under {@code /springboard/redis/queue/lua/} rather than a shorter path because a
 * classpath resource path is a single global namespace shared by every jar on the classpath, unlike
 * a Java package. A bare {@code /timer/} would be a plausible top-level directory for some other
 * library, and a shaded or fat jar merging two identically-named entries silently keeps one of them
 * — with no build error, and a failure only at {@link #LuaScripts(RedissonClient)} on first use.
 * Keep the {@code springboard} prefix.
 */
final class LuaScripts {

	/** Script base-names, resolved from {@code /springboard/redis/queue/lua/<name>.lua} on the classpath. */
	public static final List<String> NAMES = List.of(
			"addJob", "addDelayedJob", "raiseDelayedJobs",
			"checkStalledJobs", "removeJob", "finishJob", "retryJob", "dropPhantomJob");

	private final RScript script;
	private final Map<String, String> source = new ConcurrentHashMap<>();
	private final Map<String, String> sha = new ConcurrentHashMap<>();

	public LuaScripts(RedissonClient client) {
		// No client-side retry: every mutating script repeats its effect if re-sent after a reply
		// timeout (addJob enqueues a second job, finishJob re-queues a retry twice). A timeout reaches
		// the caller instead, as RedisClient does for its non-idempotent calls.
		this.script = client.getScript(OptionalOptions.defaults().codec(StringCodec.INSTANCE).retryAttempts(0));
		for (String name : NAMES) {
			source.put(name, read("/springboard/redis/queue/lua/" + name + ".lua"));
		}
	}

	/** SCRIPT LOAD every script and cache its SHA. Call once the connection is ready. */
	public void ensureLoaded() {
		for (String name : NAMES) {
			sha.put(name, script.scriptLoad(source.get(name)));
		}
	}

	/** SHA of a script, loading it on demand if needed. For use with pipelined {@code EVALSHA}. */
	public String sha(String name) {
		String digest = sha.get(name);
		if (digest == null) {
			digest = script.scriptLoad(source.get(name));
			sha.put(name, digest);
		}
		return digest;
	}

	/**
	 * Evaluate a script by name. Loads it on demand if not yet cached, and falls back to a full
	 * {@code EVAL} if the server evicted the script ({@code NOSCRIPT}).
	 */
	public <R> R eval(String name, RScript.ReturnType returnType, List<Object> keys, Object... argv) {
		String digest = sha.get(name);
		if (digest == null) {
			digest = script.scriptLoad(source.get(name));
			sha.put(name, digest);
		}
		try {
			return script.evalSha(RScript.Mode.READ_WRITE, digest, returnType, keys, argv);
		} catch (RedisException e) {
			if (isNoScript(e)) {
				String reloaded = script.scriptLoad(source.get(name));
				sha.put(name, reloaded);
				return script.eval(RScript.Mode.READ_WRITE, source.get(name), returnType, keys, argv);
			}
			throw e;
		}
	}

	/**
	 * Whether a failure was caused by the server evicting a script ({@code NOSCRIPT}) rather than
	 * some other error. Public so pipelined callers (e.g. a batched {@code EVALSHA} outside this
	 * class) can detect the same condition and retry, since a batch's per-command failures don't
	 * flow through {@link #eval}'s own retry path.
	 */
	public static boolean isNoScript(Throwable t) {
		String msg = t.getMessage();
		return msg != null && msg.contains("NOSCRIPT");
	}

	private String read(String resource) {
		try (InputStream in = LuaScripts.class.getResourceAsStream(resource)) {
			if (in == null) {
				throw new IllegalStateException("missing Lua resource: " + resource);
			}
			return new String(in.readAllBytes(), StandardCharsets.UTF_8);
		} catch (IOException e) {
			throw new UncheckedIOException("failed reading " + resource, e);
		}
	}
}
