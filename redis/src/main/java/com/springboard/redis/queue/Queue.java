package com.springboard.redis.queue;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;
import com.springboard.context.MDCContext;
import com.springboard.exception.ObjectParserException;
import com.springboard.context.CustomHeaders;
import com.springboard.utils.DefaultObjectMapper;
import com.google.common.cache.Cache;
import com.google.common.cache.CacheBuilder;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import java.util.function.LongConsumer;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.exception.ExceptionUtils;
import org.redisson.api.BatchOptions;
import org.redisson.api.RBatch;
import org.redisson.api.RFuture;
import org.redisson.api.RMap;
import org.redisson.api.RScript;
import org.redisson.api.RScriptAsync;
import org.redisson.api.RSet;
import org.redisson.api.RTopic;
import org.redisson.api.RedissonClient;
import org.redisson.api.listener.BaseStatusListener;
import org.redisson.client.codec.StringCodec;
import org.slf4j.MDC;

/**
 * A Redis-backed delayed job queue. Wires the shared
 * Redisson client, the Lua scripts, backoff registry, and job codec, and exposes the produce API.
 * Worker processing, stalled-job recovery, delayed activation, events, and inspection are layered
 * on in later components.
 *
 * <p><b>Event ordering differs from bee-queue.</b> bee-queue emits listener callbacks synchronously,
 * inline with the state change that caused them. Here, every callback — local ({@code onSucceeded},
 * {@code onFailed}, ...) and remote ({@code onJob*} via pub/sub) — is delivered on a dedicated
 * dispatcher thread (see {@link #dispatch}), deliberately decoupled from the thread that drove the
 * Redis mutation. A caller can therefore observe {@link #checkHealth()} already reflecting a
 * completed job before that job's {@code onSucceeded} callback has fired. This is intentional: it
 * keeps a slow or misbehaving listener off the threads doing {@code BRPOPLPUSH} and Lua evaluation,
 * and it is what makes the dispatch queue boundable (see {@link #droppedEvents()}). Code written
 * against bee-queue's synchronous-emission assumption will race if ported as-is.
 *
 * <p>This instance's own failure outcomes ({@code onRetrying}, {@code onFailed},
 * {@code onFailedFatal}) go through a second dispatcher thread that never drops: when its queue is
 * full the worker that produced the outcome waits, holding its concurrency slot. Everything else may
 * be shed under load. A listener can therefore be called on both threads at once and must be
 * thread-safe.
 */
@Slf4j
public final class Queue<T> {

	private final String name;
	private final QueueSettings settings;
	private final RedisKeys keys;
	private final RedissonSupport support;
	private final RedissonClient client;
	private final LuaScripts lua;
	private final BackoffRegistry backoffRegistry = new BackoffRegistry();
	private final JobCodec<T> codec;
	private final ObjectMapper eventMapper = DefaultObjectMapper.getInstance();
	private final ExecutorService asyncExecutor = Executors.newVirtualThreadPerTaskExecutor();

	/** Local cache of jobs created/fetched through this instance (when {@code storeJobs}). */
	final Map<String, Job<T>> jobs = new ConcurrentHashMap<>();

	/**
	 * Ids whose terminal event has arrived recently (when {@code storeJobs}). A job can finish on
	 * another pod, and its event arrive, before the thread that saved or read it has put it in
	 * {@link #jobs}; without this the late put would never be evicted. Bounded and short-lived:
	 * it only has to cover the gap between a save and its cache put.
	 */
	private final Cache<String, Boolean> finishedIds = CacheBuilder.newBuilder()
			.maximumSize(10_000)
			.expireAfterWrite(Duration.ofMinutes(1))
			.build();

	private final List<QueueListener<T>> listeners = new CopyOnWriteArrayList<>();
	/** Bounded: an unbounded queue turns one slow listener into an OOM. */
	private final ExecutorService dispatcher;
	/** This instance's failure outcomes: bounded, but blocks the worker instead of dropping. */
	private final ThreadPoolExecutor failureDispatcher;
	private final AtomicLong droppedEvents = new AtomicLong();
	/** Bounds concurrent {@link #saveJobAsync} calls; the executor behind them is unbounded. */
	private final Semaphore asyncSaveSlots;
	private final StalledJobMonitor stallMonitor;

	/** Guards connect() so a concurrent caller cannot double-subscribe while ready is still false. */
	private final ReentrantLock connectLock = new ReentrantLock();

	/**
	 * MDC key for the correlation id, mirroring the wire header name per springboard's logging
	 * convention. Queue work runs on background threads that neither the HTTP {@code
	 * RequestInterceptor} nor the Kafka {@code MdcRecordInterceptor} ever touches, so without this
	 * every queue log line lands with an empty correlation slot — the same gap
	 * {@code MdcSchedulingTaskDecorator} fills for {@code @Scheduled}.
	 */
	private static final String REQUEST_ID_KEY = CustomHeaders.REQUEST_ID_HEADER.getKey();

	private volatile boolean ready = false;
	private volatile boolean paused = false;
	private volatile boolean closed = false;
	private JobHandler<T, ?> handler;
	private WorkerLoop worker;
	private int workerConcurrency;
	private DelayedJobActivator delayedActivator;
	private SystemClock delayedClock;
	/** Created unconditionally (a cheap client-side proxy, no I/O) so {@link #reportProgress} can
	 *  publish regardless of {@code getEvents} — publishing and subscribing are independent; only
	 *  the subscription in {@link #subscribe()} is conditional. */
	private final RTopic eventsTopic;
	private int eventsListenerId = -1;
	private RTopic earlierDelayedTopic;
	private int earlierDelayedListenerId = -1;
	/** Separate id: the status listener is registered alongside the message listener. */
	private int earlierDelayedStatusListenerId = -1;

	// --- cached per-instance Redisson handles and Lua key lists, computed once instead of per call.
	// Every one of these depends only on `keys`/`client`, which are fixed for the queue's lifetime;
	// finishJobKeys and jobsMap in particular are read on every single job at scale. ---
	private final RMap<String, String> jobsMap;
	private final RSet<String> stallingSet;
	private final List<Object> addJobKeys;
	private final List<Object> addDelayedJobKeys;
	private final List<Object> removeJobKeys;
	private final List<Object> retryJobKeys;
	private final List<Object> dropPhantomJobKeys;
	private final List<Object> finishJobKeys;
	private final List<Object> checkStalledJobsKeys;
	private final List<Object> raiseDelayedJobsKeys;

	private Queue(String name, QueueSettings settings, JobCodec<T> codec) {
		this.name = name;
		this.settings = settings;
		this.codec = codec;
		this.keys = new RedisKeys(name);
		this.support = RedissonSupport.from(settings);
		this.client = support.client();
		this.lua = new LuaScripts(client);
		this.eventsTopic = client.getTopic(keys.events(), StringCodec.INSTANCE);
		this.jobsMap = client.getMap(keys.jobs(), StringCodec.INSTANCE);
		this.stallingSet = client.getSet(keys.stalling(), StringCodec.INSTANCE);
		this.addJobKeys = List.of(keys.id(), keys.jobs(), keys.waiting());
		this.addDelayedJobKeys = List.of(keys.id(), keys.jobs(), keys.delayed(), keys.earlierDelayed());
		this.removeJobKeys = List.of(keys.succeeded(), keys.failed(), keys.waiting(), keys.active(),
				keys.stalling(), keys.jobs(), keys.delayed());
		this.retryJobKeys = List.of(keys.failed(), keys.waiting(), keys.jobs(), keys.succeeded());
		this.dropPhantomJobKeys = List.of(keys.active(), keys.stalling());
		this.finishJobKeys = List.of(keys.active(), keys.stalling(), keys.jobs(), keys.waiting(),
				keys.delayed(), keys.earlierDelayed(), keys.succeeded(), keys.failed(), keys.events());
		this.checkStalledJobsKeys = List.of(keys.stallBlock(), keys.stalling(), keys.waiting(), keys.active());
		this.raiseDelayedJobsKeys = List.of(keys.delayed(), keys.waiting());
		this.asyncSaveSlots = new Semaphore(settings.getMaxInFlightAsyncSaves());
		this.dispatcher = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS,
				new ArrayBlockingQueue<>(settings.getEventDispatchQueueCapacity()),
				daemon("tq-events"),
				// Shed load rather than growing without bound. Counted, never silent.
				(task, executor) -> droppedEvents.incrementAndGet());
		this.failureDispatcher = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS,
				new ArrayBlockingQueue<>(settings.getEventDispatchQueueCapacity()),
				daemon("tq-failures"),
				this::waitForFailureSlot);
		this.stallMonitor = new StalledJobMonitor(settings.getStallInterval().toMillis(),
				this::doStalledCheck, this::clearStalling, this::emitError);
		if (settings.isActivateDelayedJobs()) {
			this.delayedClock = new SystemClock();
			this.delayedActivator = new DelayedJobActivator(settings.getNearTermWindow().toMillis(),
					delayedClock, this::raiseDelayedJobs, n -> dispatch(l -> l.onRaisedJobs(n)),
					asyncExecutor, this::emitError,
					settings.getInitialRedisFailureRetryDelay().toMillis());
			setDelayedTimerHook(delayedActivator::schedule);
		}
		if (settings.isAutoConnect()) {
			connect();
		}
	}

	private ThreadFactory daemon(String name) {
		return r -> {
			Thread t = new Thread(r, name);
			t.setDaemon(true);
			return t;
		};
	}

	public static <T> Queue<T> create(String name, Class<T> dataType, QueueSettings settings) {
		return new Queue<>(name, settings, JobCodec.forType(dataType));
	}

	public static <T> Queue<T> create(String name, JobCodec<T> codec, QueueSettings settings) {
		return new Queue<>(name, settings, codec);
	}

	/**
	 * Load scripts, subscribe to pub/sub channels, and mark the queue ready. Idempotent and safe to
	 * call from multiple threads: without the lock, two concurrent callers could both observe
	 * {@code ready == false} and double-subscribe.
	 *
	 * <p>Unlike bee-queue's async {@code connect()}, this is synchronous — by the time it returns,
	 * the queue genuinely is ready, which is what makes {@link #awaitReady()} trivial.
	 */
	public void connect() {
		connectLock.lock();
		try {
			if (ready) {
				return;
			}
			if (settings.isEnsureScripts()) {
				lua.ensureLoaded();
			}
			subscribe();
			ready = true;
			if (delayedActivator != null) {
				// Initial raise of already-due jobs and arm the timer for the next one.
				delayedActivator.start();
			}
			dispatch(QueueListener::onReady);
		} finally {
			connectLock.unlock();
		}
	}

	/**
	 * Block until the queue is ready, connecting now if {@code autoConnect} was disabled and nothing
	 * has connected yet. A no-op once already ready.
	 */
	public void awaitReady() {
		if (!ready) {
			connect();
		}
	}

	private void subscribe() {
		if (settings.isGetEvents()) {
			// The listener runs on a Redisson I/O thread, so it only hands the raw payload off.
			// Decoding and fan-out happen on the dispatcher thread.
			eventsListenerId = eventsTopic.addListener(String.class,
					(channel, message) -> submitToDispatcher(() -> handleEventMessage(message)));
		}
		if (settings.isActivateDelayedJobs()) {
			earlierDelayedTopic = client.getTopic(keys.earlierDelayed(), StringCodec.INSTANCE);
			// Deliberately NOT routed through the dispatcher: this is a parse plus a lock plus a
			// timer arm (microseconds, no I/O), and dropping one would delay a due job by up to
			// nearTermWindow (20 min by default). It must not be sheddable.
			earlierDelayedListenerId = earlierDelayedTopic.addListener(String.class,
					(channel, message) -> {
						try {
							delayedActivator.schedule(Long.parseLong(message.trim()));
						} catch (NumberFormatException ignored) {
							// Not a timestamp; ignore.
						}
					});
			// Redis pub/sub is fire-and-forget, so a hint published while this subscription was
			// down is simply gone -- and unlike a failed raise it cannot be retried, because nobody
			// knows it existed. The zset is the source of truth though, so re-read it whenever the
			// subscription is (re-)established: Redisson re-subscribes automatically after a
			// reconnect and fires onSubscribe again. That turns a dropped hint from "late by up to
			// nearTermWindow" into "late by the reconnect".
			earlierDelayedStatusListenerId = earlierDelayedTopic.addListener(new BaseStatusListener() {
				@Override
				public void onSubscribe(String channel) {
					delayedActivator.resync();
				}
			});
		}
	}

	/**
	 * Detach the pub/sub listeners registered by {@link #subscribe()}. Essential when the
	 * {@link RedissonClient} was injected rather than built here: it outlives the queue, so the
	 * listeners would stay registered forever and every close/reopen cycle would add another set.
	 */
	private void unsubscribe() {
		try {
			if (eventsListenerId >= 0) {
				// eventsTopic itself is always non-null now (created unconditionally); only the
				// subscription is conditional.
				eventsTopic.removeListener(eventsListenerId);
				eventsListenerId = -1;
			}
			if (earlierDelayedTopic != null && earlierDelayedListenerId >= 0) {
				earlierDelayedTopic.removeListener(earlierDelayedListenerId);
				earlierDelayedListenerId = -1;
			}
			if (earlierDelayedTopic != null && earlierDelayedStatusListenerId >= 0) {
				earlierDelayedTopic.removeListener(earlierDelayedStatusListenerId);
				earlierDelayedStatusListenerId = -1;
			}
		} catch (RuntimeException e) {
			// The connection may already be going away; there is nothing further to release.
			emitError(e);
		}
	}

	public boolean isReady() {
		return ready;
	}

	/**
	 * Reject an operation after {@link #close()}. Guards every public produce/read/mutate method —
	 * without it, a call after close either throws whatever the underlying client happens to throw
	 * (confusing on an owned, already-shut-down client) or, on an <b>injected</b> client that stays
	 * alive, silently succeeds against a queue nobody is draining anymore.
	 *
	 * <p>Deliberately checks {@code closed}, not {@code paused}: {@code paused} flips at the start
	 * of {@code close()}, before in-flight jobs drain, and bee-queue's own {@code _commandable}
	 * permits non-blocking ops during that window too.
	 */
	private void checkCommandable() {
		if (closed) {
			throw new QueueClosedException("queue '" + name + "' is closed");
		}
	}

	public String name() {
		return name;
	}

	public QueueSettings settings() {
		return settings;
	}

	RedisKeys keys() {
		return keys;
	}

	RedissonClient client() {
		return client;
	}

	LuaScripts lua() {
		return lua;
	}

	JobCodec<T> codec() {
		return codec;
	}

	public BackoffRegistry backoffRegistry() {
		return backoffRegistry;
	}

	RedissonSupport support() {
		return support;
	}

	// --- produce API ---

	public Job<T> createJob(T data) {
		return new Job<>(this, null, data, null);
	}

	Job<T> saveJob(Job<T> job) {
		checkCommandable();
		captureRequestId(job);
		String data = codec.toJson(job);
		String id = job.getId() == null ? "" : job.getId();
		String newId;
		if (job.getOptions().getDelay() != null) {
			newId = lua.eval("addDelayedJob", RScript.ReturnType.VALUE,
					addDelayedJobKeys, id, data, String.valueOf(job.getOptions().getDelay()));
		} else {
			newId = lua.eval("addJob", RScript.ReturnType.VALUE, addJobKeys, id, data);
		}
		job.setIdInternal(newId);
		afterJobSaved(job, newId);
		return job;
	}

	/**
	 * Post-save bookkeeping shared by the single-job and batch save paths: populate the local cache
	 * (when enabled) and, for a newly-persisted delayed job, bring this instance's own delayed-job
	 * timer forward immediately rather than waiting on the {@code earlierDelayed} pub/sub round trip.
	 */
	private void afterJobSaved(Job<T> job, String newId) {
		if (newId == null) {
			return;
		}
		if (settings.isStoreJobs()) {
			cacheJob(newId, job);
		}
		if (job.getOptions().getDelay() != null && settings.isActivateDelayedJobs() && delayedTimerHook != null) {
			delayedTimerHook.accept(job.getOptions().getDelay());
		}
	}

	/**
	 * Save asynchronously, bounded to {@code maxInFlightAsyncSaves} concurrent saves.
	 *
	 * <p><b>This blocks</b> once that many saves are outstanding, despite returning a future. That is
	 * deliberate: the executor behind it is unbounded, so a caller looping without awaiting would
	 * otherwise create one virtual thread per job, each pinning a {@link Job} and its payload.
	 * Blocking the producer is the correct signal that Redis cannot accept work as fast as it is being
	 * offered. Blocking is cheap if the caller is itself on a virtual thread.
	 */
	CompletableFuture<Job<T>> saveJobAsync(Job<T> job) {
		checkCommandable();
		// Capture the correlation id HERE, on the caller's thread. The save itself runs on
		// asyncExecutor via supplyAsync, which does not propagate MDC -- so capturing inside
		// saveJob would read an empty MDC and silently enqueue the job with no id, while the
		// synchronous save() path worked fine. Idempotent, so saveJob's own call is then a no-op.
		captureRequestId(job);
		try {
			asyncSaveSlots.acquire();
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			return CompletableFuture.failedFuture(e);
		}
		try {
			// whenComplete, not thenRun: the permit must be returned on failure too.
			return CompletableFuture.supplyAsync(() -> saveJob(job), asyncExecutor)
					.whenComplete((result, error) -> asyncSaveSlots.release());
		} catch (RuntimeException e) {
			asyncSaveSlots.release();
			throw e;
		}
	}

	/**
	 * Pipeline-save a batch of jobs, in chunks of {@code saveAllChunkSize}. Returns the per-job
	 * failures; empty if all succeeded.
	 *
	 * <p>Chunked because Redisson's default batch mode buffers every queued command <b>in client
	 * memory</b> until {@code execute()}. A single un-chunked batch therefore holds one full
	 * serialized job payload per element — a million-job iterable exhausts the heap before anything
	 * reaches Redis. Chunking caps that at the chunk size while keeping the pipelining benefit.
	 *
	 * <p>The iterable is consumed lazily, so it may be larger than memory as long as it streams.
	 *
	 * <p>Residual bound: the returned error map grows with the number of <b>failures</b>, not with the
	 * batch size. That is inherent to the per-job-error contract — a batch where everything fails
	 * still accumulates one entry per job. Chunk large batches at the call site if that matters.
	 */
	public Map<Job<T>, Throwable> saveAll(Iterable<Job<T>> batch) {
		checkCommandable();
		Map<Job<T>, Throwable> errors = new LinkedHashMap<>();
		int chunkSize = settings.getSaveAllChunkSize();
		List<Job<T>> chunk = new ArrayList<>(Math.min(chunkSize, 1024));

		for (Job<T> job : batch) {
			chunk.add(job);
			if (chunk.size() >= chunkSize) {
				flushSaveChunk(chunk, errors);
				chunk.clear();
			}
		}
		if (!chunk.isEmpty()) {
			flushSaveChunk(chunk, errors);
		}
		return errors;
	}

	/** Pipeline one chunk and settle every job in it before the next chunk is built. */
	private void flushSaveChunk(List<Job<T>> chunk, Map<Job<T>, Throwable> errors) {
		// No retry, for the reason LuaScripts gives: a re-sent addJob enqueues every job twice.
		RBatch rBatch = client.createBatch(BatchOptions.defaults().retryAttempts(0));
		RScriptAsync script = rBatch.getScript(StringCodec.INSTANCE);
		Map<Job<T>, RFuture<Object>> futures = new LinkedHashMap<>();

		for (Job<T> job : chunk) {
			try {
				captureRequestId(job);
				String data = codec.toJson(job);
				String id = job.getId() == null ? "" : job.getId();
				RFuture<Object> future;
				if (job.getOptions().getDelay() != null) {
					future = script.evalShaAsync(RScript.Mode.READ_WRITE, lua.sha("addDelayedJob"),
							RScript.ReturnType.VALUE, addDelayedJobKeys,
							id, data, String.valueOf(job.getOptions().getDelay()));
				} else {
					future = script.evalShaAsync(RScript.Mode.READ_WRITE, lua.sha("addJob"),
							RScript.ReturnType.VALUE, addJobKeys, id, data);
				}
				futures.put(job, future);
			} catch (RuntimeException e) {
				errors.put(job, e);
			}
		}

		if (futures.isEmpty()) {
			// Every job in the chunk failed to serialize; nothing to send.
			return;
		}

		try {
			rBatch.execute();
		} catch (RuntimeException e) {
			if (!LuaScripts.isNoScript(e)) {
				throw e;
			}
			// The whole pipeline used a locally-cached sha the server no longer has (a restart or
			// SCRIPT FLUSH since we last loaded it). Confirmed empirically: Redisson's batch
			// execute() throws here rather than leaving the failure on each command's individual
			// future, so there is nothing left to salvage from `futures` — retry every job in the
			// chunk via the single-job path, whose lua.eval() already reloads and retries.
			for (Job<T> job : futures.keySet()) {
				try {
					saveJob(job);
				} catch (RuntimeException retryFailure) {
					errors.put(job, retryFailure);
				}
			}
			return;
		}

		for (Map.Entry<Job<T>, RFuture<Object>> entry : futures.entrySet()) {
			Job<T> job = entry.getKey();
			try {
				Object newId = entry.getValue().toCompletableFuture().join();
				String idStr = newId == null ? null : newId.toString();
				job.setIdInternal(idStr);
				afterJobSaved(job, idStr);
			} catch (Throwable t) {
				Throwable cause = t.getCause() != null ? t.getCause() : t;
				if (LuaScripts.isNoScript(cause)) {
					// Defense in depth for the case execute() itself did NOT throw (e.g. a batch
					// mode where only some commands' scripts were missing) but an individual
					// future still carries the failure.
					try {
						saveJob(job);
						continue;
					} catch (RuntimeException retryFailure) {
						errors.put(job, retryFailure);
						continue;
					}
				}
				errors.put(job, cause);
			}
		}
	}

	// --- mutate ---

	public Queue<T> removeJob(String jobId) {
		checkCommandable();
		lua.eval("removeJob", RScript.ReturnType.VALUE, removeJobKeys, jobId);
		if (settings.isStoreJobs()) {
			jobs.remove(jobId);
		}
		return this;
	}

	/**
	 * Requeue a job for another attempt, clearing it from both terminal sets. A job whose data has
	 * already been removed is <b>not</b> requeued — pushing its id would manufacture a phantom that
	 * churns between {@code active} and {@code waiting} forever.
	 */
	public Queue<T> retryJob(String jobId) {
		checkCommandable();
		lua.eval("retryJob", RScript.ReturnType.VALUE, retryJobKeys, jobId);
		return this;
	}

	void reportProgress(Job<T> job, Object progress) {
		checkCommandable();
		if (progress == null) {
			throw new IllegalArgumentException("Progress cannot be empty");
		}
		job.setProgress(progress);
		String payload = writeEvent(new EventMessage(job.getId(), "progress", progress));
		eventsTopic.publish(payload);
	}

	public boolean isInSet(String set, String jobId) {
		checkCommandable();
		RSet<String> rSet = client.getSet(keys.key(set), StringCodec.INSTANCE);
		return rSet.contains(jobId);
	}

	// --- read ---

	public Job<T> getJob(String jobId) {
		checkCommandable();
		if (settings.isStoreJobs()) {
			// Single lookup: a containsKey/get pair can observe a concurrent eviction between the
			// two calls and return null without falling back to Redis.
			Job<T> cached = jobs.get(jobId);
			if (cached != null) {
				return cached;
			}
		}
		String data = jobsMap.get(jobId);
		if (data == null) {
			return null;
		}
		Job<T> job = codec.fromJson(this, jobId, data);
		if (settings.isStoreJobs() && !isTerminal(job.getStatus())) {
			// A finished job gets no further event, so caching it would keep it forever.
			cacheJob(jobId, job);
		}
		return job;
	}

	private boolean isTerminal(JobStatus status) {
		return status == JobStatus.SUCCEEDED || status == JobStatus.FAILED;
	}

	/**
	 * Puts a job in the local cache unless its terminal event has already gone by. Put first, then
	 * check: {@link #evictFinished} records the id first, then removes, so whichever order the two
	 * threads interleave in, the entry doesn't survive.
	 */
	private void cacheJob(String id, Job<T> job) {
		jobs.put(id, job);
		if (finishedIds.getIfPresent(id) != null) {
			jobs.remove(id);
		}
	}

	private void evictFinished(String id) {
		finishedIds.put(id, Boolean.TRUE);
		jobs.remove(id);
	}

	// --- processing ---

	/** Start configuring a worker fluently: {@code queue.newWorker().concurrency(4).handler(...).start()}. */
	public WorkerBuilder<T> newWorker() {
		return new WorkerBuilder<>(this);
	}

	public <R> Queue<T> process(JobHandler<T, R> handler) {
		return process(settings.getConcurrency(), handler);
	}

	public <R> Queue<T> process(int concurrency, JobHandler<T, R> handler) {
		if (!settings.isWorker()) {
			throw new IllegalStateException("Cannot process on a non-worker");
		}
		if (this.handler != null) {
			throw new IllegalStateException("Cannot call process twice");
		}
		if (paused) {
			throw new IllegalStateException("closed");
		}
		this.handler = handler;
		workerConcurrency = concurrency;
		WorkerConnectionBudget.SHARED.reserve(client, concurrency)
				.ifPresent(warning -> log.warn("job-queue '{}': {}", name, warning));
		doStalledCheck();
		stallMonitor.startPeriodic();
		worker = new WorkerLoop(client, keys.waiting(), keys.active(), concurrency,
				settings.getPollTimeout(), settings.getInitialRedisFailureRetryDelay(),
				this::runJobById, this::emitError);
		worker.start();
		log.info("job-queue '{}' processing with concurrency {}", name, concurrency);
		activateDelayed();
		return this;
	}

	private void runJobById(String jobId) {
		Job<T> job = fetchJob(jobId);
		if (job == null) {
			// Removed after BRPOPLPUSH handed out the id. It must be dropped from `active`,
			// otherwise the stall check shuttles it back to `waiting` and it cycles forever.
			dropPhantom(jobId);
			return;
		}
		runJob(job);
	}

	/** Discard an acquired id that has no job data behind it. */
	private void dropPhantom(String jobId) {
		lua.eval("dropPhantomJob", RScript.ReturnType.VALUE, dropPhantomJobKeys, jobId);
	}

	private Job<T> fetchJob(String jobId) {
		String data = jobsMap.get(jobId);
		return data == null ? null : codec.fromJson(this, jobId, data);
	}

	/**
	 * Stamp the producer's correlation id onto the job before it is serialized, so the worker that
	 * eventually runs it can log under the same id. Caller-wins: an id already on the job (a retry,
	 * or a caller who set it deliberately) is left alone.
	 */
	private void captureRequestId(Job<T> job) {
		if (job.getOptions().getReqId() == null) {
			job.getOptions().setReqId(MDC.get(REQUEST_ID_KEY));
		}
	}

	/**
	 * Mint a correlation id for a background operation that has none, returning whether we
	 * established it — the caller must pass that back to {@link #clearRequestId(boolean)} so we only
	 * ever clear what we put there. Same caller-wins discipline as
	 * {@code MdcSchedulingTaskDecorator}.
	 *
	 * <p>Uses {@link UUID} rather than springboard's {@code IdGenerator} because that is a Spring
	 * bean and a {@link Queue} is deliberately constructible without a Spring context (every unit
	 * test does exactly that).
	 */
	private boolean ensureRequestId(String preferred) {
		if (MDC.get(REQUEST_ID_KEY) != null) {
			return false;
		}
		MDC.put(REQUEST_ID_KEY, preferred != null ? preferred : UUID.randomUUID().toString());
		return true;
	}

	private void clearRequestId(boolean owned) {
		if (owned) {
			MDC.remove(REQUEST_ID_KEY);
		}
	}

	private void runJob(Job<T> job) {
		boolean owned = ensureRequestId(job.getOptions().getReqId());
		try {
			runJobInRequestContext(job);
		} finally {
			clearRequestId(owned);
		}
	}

	private void runJobInRequestContext(Job<T> job) {
		String id = job.getId();
		stallMonitor.register(id);

		Object result = null;
		Throwable error = null;
		CompletableFuture<Void> overrunningHandler = null;
		try {
			Long timeout = job.getOptions().getTimeout();
			if (timeout != null && timeout > 0) {
				CompletableFuture<Void> handlerFinished = new CompletableFuture<>();
				// Settles who owns the handler when the timeout races its start: a task cancelled
				// before its thread ran never runs its finally, so waiting on it would never end.
				AtomicBoolean claimed = new AtomicBoolean();
				// The handler runs on another thread here, so the id has to travel with it;
				// MDCContext.wrap snapshots the caller's MDC and restores it there.
				Future<?> future = asyncExecutor.submit(MDCContext.wrap(() -> {
					if (!claimed.compareAndSet(false, true)) {
						return null;
					}
					try {
						return handler.handle(job);
					} finally {
						handlerFinished.complete(null);
					}
				}));
				try {
					result = future.get(timeout, TimeUnit.MILLISECONDS);
				} catch (TimeoutException te) {
					boolean started = !claimed.compareAndSet(false, true);
					future.cancel(true);
					error = new RuntimeException("Job " + id + " timed out (" + timeout + " ms)");
					if (started && !handlerFinished.isDone()) {
						// cancel(true) only interrupts, and Java cannot force a handler that ignores
						// it to stop. It keeps running and will overlap the retry, so surface that.
						overrunningHandler = handlerFinished;
						emitWarn(new IllegalStateException("Job " + id + " timed out after "
								+ timeout + " ms but its handler is still running; it will overlap"
								+ " the retry and keeps its concurrency slot until it returns."
								+ " Handlers must be idempotent and should honour interruption."));
					}
				} catch (ExecutionException ee) {
					error = ee.getCause() != null ? ee.getCause() : ee;
				}
			} else {
				result = handler.handle(job);
			}
		} catch (Throwable t) {
			error = t;
		}

		try {
			FinishOutcome outcome = finishJob(error, result, job);
			emitOutcome(job, outcome);
		} finally {
			// Unregister only after finishJob's LREM has taken the id out of `active`. Doing it
			// earlier leaves the job in `active` with no liveness heartbeat, so a stall check
			// landing in that window reclaims a job that is completing: it runs a second time and
			// ends up in `succeeded` and `waiting` at once. The finally still guarantees
			// unregistration if finishJob throws QueueClosedException.
			stallMonitor.unregister(id);
			if (overrunningHandler != null) {
				// Hold the worker's permit until the handler really returns. Releasing it on the
				// timeout would let handlers that ignore interrupts (a hung downstream call) pile
				// up past `concurrency` without bound, each holding whatever it was waiting on.
				overrunningHandler.join();
			}
		}
	}

	private FinishOutcome finishJob(Throwable err, Object data, Job<T> job) {
		if (closed) {
			throw new QueueClosedException("unable to update the status of "
					+ (err != null ? "failed" : "succeeded") + " job " + job.getId());
		}
		long delay = err != null ? job.computeDelay() : -1;
		JobStatus status = err != null
				? (delay >= 0 ? JobStatus.RETRYING : JobStatus.FAILED)
				: JobStatus.SUCCEEDED;
		job.setStatus(status);
		if (err != null) {
			job.getOptions().getStacktraces().addFirst(ExceptionUtils.getStackTrace(err));
		}

		boolean remove = false;
		String delayTime = "-1";
		switch (status) {
			case RETRYING -> {
				job.getOptions().setRetries(job.getOptions().getRetries() - 1);
				delayTime = delay == 0 ? "-1" : String.valueOf(System.currentTimeMillis() + delay);
			}
			case FAILED -> remove = settings.isRemoveOnFailure();
			case SUCCEEDED -> remove = settings.isRemoveOnSuccess();
			default -> { }
		}

		// finishJob.lua's remove==1 branches only HDEL and never read this argument (verified in
		// the script), so skip a full-payload serialization that would be thrown away.
		String jobData = remove ? "" : codec.toJson(job);
		boolean send = settings.isSendEvents();
		String eventData = "";
		if (send) {
			Object payload = err != null ? err.getMessage() : data;
			eventData = writeEvent(new EventMessage(job.getId(), status.wire(), payload));
		}

		lua.eval("finishJob", RScript.ReturnType.VALUE, finishJobKeys,
				job.getId(), status.wire(), jobData, remove ? "1" : "0", delayTime, send ? "1" : "0", eventData);

		return new FinishOutcome(status, err != null ? err : data);
	}

	private void emitOutcome(Job<T> job, FinishOutcome outcome) {
		switch (outcome.status()) {
			case SUCCEEDED -> dispatch(l -> l.onSucceeded(job, outcome.result()));
			case RETRYING -> {
				Throwable e = (Throwable) outcome.result();
				// onFailed too, for retrying jobs (backwards-compat). One task, so both reach a listener or neither.
				dispatchFailure(l -> {
					try {
						l.onRetrying(job, e);
					} finally {
						l.onFailed(job, e);
					}
				});
			}
			case FAILED -> {
				Throwable e = (Throwable) outcome.result();
				dispatchFailure(l -> {
					try {
						l.onFailed(job, e);
					} finally {
						l.onFailedFatal(job, e);
					}
				});
			}
			default -> { }
		}
	}

	// --- stalled-job recovery ---

	/**
	 * Run the stalled-job check now and return how many jobs were reclaimed. Useful for operational
	 * recovery and for tests; the periodic check runs on its own schedule once {@link #process} is
	 * called.
	 *
	 * <p>Returns 0 when another instance holds the {@code stallBlock} mutex — that is a skipped
	 * check, not an absence of stalled jobs.
	 */
	public int checkStalledJobs() {
		checkCommandable();
		return doStalledCheck();
	}

	private int doStalledCheck() {
		boolean owned = ensureRequestId(null);
		try {
			Object result = lua.eval("checkStalledJobs", RScript.ReturnType.LIST, checkStalledJobsKeys,
					String.valueOf(settings.getStallInterval().toMillis()));
			if (result instanceof List<?> stalled) {
				if (!stalled.isEmpty()) {
					// One callback carrying the batch. A task per id would let a mass reclaim flood
					// the dispatcher and push every other event out of the queue.
					List<String> ids = stalled.stream().map(String::valueOf).toList();
					dispatch(l -> l.onStalled(ids));
				}
				return stalled.size();
			}
			return 0;
		} finally {
			clearRequestId(owned);
		}
	}

	/**
	 * Liveness heartbeat: clear every in-flight job id from {@code stalling} in a single round trip.
	 * Batched deliberately — see {@link StalledJobMonitor} for why a per-job heartbeat starves.
	 */
	private void clearStalling(Set<String> jobIds) {
		if (closed || jobIds.isEmpty()) {
			return;
		}
		stallingSet.removeAll(jobIds);
	}

	private void activateDelayed() {
		if (delayedActivator != null) {
			delayedActivator.start();
		}
	}

	/**
	 * Run one bounded {@code raiseDelayedJobs} pass. The cap keeps a mass-expiry burst from blocking
	 * Redis inside a single atomic script; {@link RaiseOutcome#morePending()} tells the activator to
	 * come straight back for the next batch.
	 */
	/** Package-private for direct testability of the score-parsing edge cases below. */
	RaiseOutcome raiseDelayedJobs() {
		boolean owned = ensureRequestId(null);
		try {
			return doRaiseDelayedJobs();
		} finally {
			clearRequestId(owned);
		}
	}

	private RaiseOutcome doRaiseDelayedJobs() {
		Object result = lua.eval("raiseDelayedJobs", RScript.ReturnType.LIST, raiseDelayedJobsKeys,
				String.valueOf(System.currentTimeMillis()),
				String.valueOf(settings.getDelayedDebounce().toMillis()),
				String.valueOf(settings.getMaxDelayedRaisePerRun()));
		long numRaised = 0;
		long nextTerm = -1;
		boolean morePending = false;
		if (result instanceof List<?> list && list.size() >= 3) {
			numRaised = toLong(list.getFirst(), 0);
			nextTerm = parseNearTerm(list.get(1));
			morePending = toLong(list.get(2), 0) == 1;
		}
		return new RaiseOutcome(numRaised, nextTerm, morePending);
	}

	private long toLong(Object value, long fallback) {
		if (value == null) {
			return fallback;
		}
		if (value instanceof Number number) {
			return number.longValue();
		}
		try {
			return Long.parseLong(value.toString().trim());
		} catch (NumberFormatException e) {
			return fallback;
		}
	}

	/**
	 * Parse the {@code nextTerm} timestamp returned by {@code raiseDelayedJobs}: a Redis ZSET score,
	 * formatted as a string, which may print with a decimal point even though every score we write
	 * is an integer millisecond timestamp. {@code Long.parseLong} alone would reject that and fall
	 * silently back to {@code -1} — which arms the delayed-job timer at {@code nearTermWindow} (20
	 * minutes by default) instead of the job's real due time, with nothing to indicate why.
	 *
	 * <p>The genuinely-unparsable branch below is defensive rather than reachable in practice — a
	 * real Redis server never returns a non-numeric score — but if it ever fires, the resulting
	 * lateness is reported instead of silent.
	 */
	private long parseNearTerm(Object value) {
		if (value == null) {
			return -1;
		}
		String s = value.toString().trim();
		if (s.isEmpty() || "-1".equals(s)) {
			return -1;
		}
		try {
			return Long.parseLong(s);
		} catch (NumberFormatException e) {
			try {
				return Math.round(Double.parseDouble(s));
			} catch (NumberFormatException e2) {
				emitError(new IllegalStateException("raiseDelayedJobs returned an unparsable "
						+ "nextTerm value '" + s + "'; falling back to the maximum delay ("
						+ settings.getNearTermWindow() + "). Delayed jobs may run up to that long late.",
						e2));
				return -1;
			}
		}
	}

	/**
	 * Handle an {@code events} pub/sub message: fan out remote listeners and update the cache.
	 * Runs on the dispatcher thread, so it notifies listeners directly rather than re-queueing.
	 */
	private void handleEventMessage(String json) {
		EventMessage message;
		try {
			message = eventMapper.readValue(json, EventMessage.class);
		} catch (JacksonException e) {
			emitError(e);
			return;
		}
		String id = message.getId();
		String event = message.getEvent();
		Object data = message.getData();
		if (event == null) {
			return;
		}
		switch (event) {
			case "progress" -> {
				notifyListeners(l -> l.onJobProgress(id, data));
				updateLocal(id, event, data);
			}
			case "succeeded" -> {
				notifyListeners(l -> l.onJobSucceeded(id, data));
				updateLocal(id, event, data);
			}
			case "failed" -> {
				String error = data == null ? null : data.toString();
				notifyListeners(l -> l.onJobFailed(id, error));
				updateLocal(id, event, data);
			}
			case "retrying" -> {
				String error = data == null ? null : data.toString();
				notifyListeners(l -> l.onJobRetrying(id, error));
				updateLocal(id, event, data);
			}
			default -> { }
		}
	}

	private String writeEvent(EventMessage message) {
		try {
			return eventMapper.writeValueAsString(message);
		} catch (JacksonException e) {
			throw new ObjectParserException("failed to serialize event", e);
		}
	}

	private void updateLocal(String id, String event, Object data) {
		if (!settings.isStoreJobs()) {
			return;
		}
		Job<T> job = jobs.get(id);
		if (job != null && "progress".equals(event)) {
			job.setProgress(data);
		} else if (job != null && "retrying".equals(event)) {
			Integer retries = job.getOptions().getRetries();
			if (retries != null) {
				job.getOptions().setRetries(retries - 1);
			}
		}
		if ("succeeded".equals(event) || "failed".equals(event)) {
			evictFinished(id);
		}
	}

	// --- inspection ---

	/** Jobs from a list/zset state ({@link JobState#WAITING}, {@link JobState#ACTIVE}, {@link JobState#DELAYED}). */
	public List<Job<T>> getJobs(JobState type, int start, int end) {
		checkCommandable();
		List<String> ids;
		switch (type) {
			case WAITING, ACTIVE ->
					ids = new ArrayList<>(client.<String>getList(type.key(keys), StringCodec.INSTANCE).range(start, end));
			case DELAYED ->
					ids = new ArrayList<>(client.<String>getScoredSortedSet(keys.delayed(), StringCodec.INSTANCE)
							.valueRange(start, end));
			default -> throw new IllegalArgumentException(
					"Improper queue type for getJobs (must be WAITING, ACTIVE, or DELAYED): " + type);
		}
		return resolveJobs(ids);
	}

	/** Jobs from a set state ({@link JobState#SUCCEEDED}, {@link JobState#FAILED}), up to {@code size}. */
	public List<Job<T>> getJobsFromSet(JobState type, int size) {
		checkCommandable();
		if (type != JobState.SUCCEEDED && type != JobState.FAILED) {
			throw new IllegalArgumentException(
					"Improper queue type for getJobsFromSet (must be SUCCEEDED or FAILED): " + type);
		}
		RSet<String> set = client.getSet(type.key(keys), StringCodec.INSTANCE);
		// SSCAN may return the same element more than once, so dedupe rather than handing the
		// caller duplicate jobs (and a short page). See redis.io/commands/scan#scan-guarantees.
		Set<String> ids = new LinkedHashSet<>();
		Iterator<String> it = set.iterator(settings.getRedisScanCount());
		while (it.hasNext() && ids.size() < size) {
			ids.add(it.next());
		}
		return resolveJobs(new ArrayList<>(ids));
	}

	private List<Job<T>> resolveJobs(List<String> ids) {
		List<Job<T>> result = new ArrayList<>();
		List<String> toFetch = new ArrayList<>();
		for (String id : ids) {
			Job<T> cached = settings.isStoreJobs() ? jobs.get(id) : null;
			if (cached != null) {
				result.addLast(cached);
			} else {
				toFetch.addLast(id);
			}
		}
		if (!toFetch.isEmpty()) {
			Map<String, String> datas = jobsMap.getAll(new HashSet<>(toFetch));
			for (String id : toFetch) {
				String data = datas.get(id);
				if (data != null) {
					result.addLast(codec.fromJson(this, id, data));
				}
			}
		}
		return result;
	}

	public HealthCheck checkHealth() {
		checkCommandable();
		RBatch batch = client.createBatch();
		RFuture<Integer> waiting = batch.getList(keys.waiting(), StringCodec.INSTANCE).sizeAsync();
		RFuture<Integer> active = batch.getList(keys.active(), StringCodec.INSTANCE).sizeAsync();
		RFuture<Integer> succeeded = batch.getSet(keys.succeeded(), StringCodec.INSTANCE).sizeAsync();
		RFuture<Integer> failed = batch.getSet(keys.failed(), StringCodec.INSTANCE).sizeAsync();
		RFuture<Integer> delayed = batch.getScoredSortedSet(keys.delayed(), StringCodec.INSTANCE).sizeAsync();
		RFuture<Object> id = batch.getBucket(keys.id(), StringCodec.INSTANCE).getAsync();
		batch.execute();

		Object idVal = id.toCompletableFuture().join();
		long newest = idVal == null ? 0 : Long.parseLong(idVal.toString());
		return new HealthCheck(
				waiting.toCompletableFuture().join(),
				active.toCompletableFuture().join(),
				succeeded.toCompletableFuture().join(),
				failed.toCompletableFuture().join(),
				delayed.toCompletableFuture().join(),
				newest);
	}

	// --- lifecycle ---

	public boolean isRunning() {
		return !paused;
	}

	public void addListener(QueueListener<T> listener) {
		listeners.add(listener);
	}

	public void close() {
		close(settings.getCloseTimeout());
	}

	public void close(Duration timeout) {
		if (paused) {
			return;
		}
		paused = true;
		// Stop hunting for other instances' stalled jobs now, but keep this instance's heartbeat
		// running until the drain below is over -- it is the only thing keeping our still-running
		// jobs out of `stalling`, and without it a graceful shutdown hands every in-flight job to
		// another pod to run a second time. See stopHeartbeat() in the finally.
		stallMonitor.stopChecks();
		if (delayedActivator != null) {
			delayedActivator.stop();
		}
		if (delayedClock != null) {
			delayedClock.close();
		}
		try {
			drainWorker(timeout);
		} finally {
			// Only now: past this point anything still in `active` genuinely is abandoned, and the
			// cluster should reclaim it.
			stallMonitor.stopHeartbeat();
		}
		closed = true;
		if (worker != null) {
			worker.shutdown();
			WorkerConnectionBudget.SHARED.release(client, workerConcurrency);
		}
		unsubscribe();
		dispatcher.shutdown();
		failureDispatcher.shutdown();
		asyncExecutor.shutdown();
		support.shutdownIfOwned();
		log.info("job-queue '{}' closed", name);
	}

	/** Stop accepting work and wait out the in-flight jobs, warning if the budget runs out. */
	private void drainWorker(Duration timeout) {
		if (worker != null) {
			worker.stop();
			boolean drained = worker.awaitDrain(timeout);
			if (!drained) {
				// Not fatal: matches bee-queue's own contract (still-running jobs get recovered as
				// stalled once another worker claims them) — but a silent timeout here previously
				// gave no signal that close() didn't wait long enough.
				// Non-fatal: the still-running jobs are reclaimed as stalled by another worker,
				// so warn rather than error - but never stay silent, it means closeTimeout is short.
				emitWarn(new IllegalStateException("queue '" + name + "' did not finish draining "
						+ "in-flight jobs within " + timeout + "; they will be recovered as stalled"));
			}
		}
	}

	/**
	 * Delete all Redis keys for this queue. Uses {@code UNLINK}, not {@code DEL}: at scale the
	 * {@code jobs} hash and the terminal sets hold millions of entries, and {@code DEL} reclaims
	 * them synchronously — blocking Redis for seconds. {@code UNLINK} hands the reclaim to a
	 * background thread.
	 */
	public void destroy() {
		checkCommandable();
		client.getKeys().unlink(keys.id(), keys.jobs(), keys.stallBlock(), keys.stalling(),
				keys.waiting(), keys.active(), keys.succeeded(), keys.failed(), keys.delayed());
	}

	private void dispatch(Consumer<QueueListener<T>> action) {
		submitToDispatcher(() -> notifyListeners(action));
	}

	/** Queues a failure outcome on {@link #failureDispatcher}; only a closed queue drops it. */
	private void dispatchFailure(Consumer<QueueListener<T>> actions) {
		try {
			failureDispatcher.execute(() -> notifyListeners(actions));
		} catch (RejectedExecutionException closing) {
			droppedEvents.incrementAndGet();
		}
	}

	/** Full queue: the worker waits for room, which slows fetching instead of losing the callback. */
	private void waitForFailureSlot(Runnable task, ThreadPoolExecutor executor) {
		if (executor.isShutdown()) {
			throw new RejectedExecutionException("queue '" + name + "' is closed");
		}
		try {
			executor.getQueue().put(task);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw new RejectedExecutionException("interrupted waiting to queue a failure callback", e);
		}
	}

	private void submitToDispatcher(Runnable task) {
		try {
			dispatcher.execute(task);
		} catch (RejectedExecutionException ignored) {
			// Dispatcher shut down during close; drop the event.
			droppedEvents.incrementAndGet();
		}
	}

	/** Invoke every listener on the calling thread, isolating their failures from each other. */
	private void notifyListeners(Consumer<QueueListener<T>> action) {
		for (QueueListener<T> listener : listeners) {
			try {
				action.accept(listener);
			} catch (Exception ignored) {
				// A misbehaving listener must not break dispatch.
			}
		}
	}

	/**
	 * Events discarded because the dispatch queue was full (a listener could not keep up) or the
	 * queue was closing. Non-zero means listeners missed callbacks — worth alerting on.
	 */
	public long droppedEvents() {
		return droppedEvents.get();
	}

	/**
	 * Report a background failure. Logs <b>and</b> dispatches to listeners: a listener is optional
	 * and {@link QueueListener#onError} defaults to a no-op, so without the log line a queue with no
	 * registered listener would fail completely silently.
	 */
	void emitError(Throwable error) {
		log.error("job-queue '{}': {}", name, ExceptionUtils.getMessage(error), error);
		dispatch(l -> l.onError(error));
	}

	/**
	 * Report a non-fatal condition — the queue recovers on its own, but an operator needs to know.
	 * Logged at {@code warn} without a stack trace (the message is the whole story), and still
	 * dispatched to {@link QueueListener#onError} so programmatic handling is unchanged.
	 */
	private void emitWarn(Throwable warning) {
		log.warn("job-queue '{}': {}", name, ExceptionUtils.getMessage(warning));
		dispatch(l -> l.onError(warning));
	}

	private record FinishOutcome(JobStatus status, Object result) {
	}

	// --- hook wired by the delayed-jobs component (Phase 5) ---
	private LongConsumer delayedTimerHook;

	void setDelayedTimerHook(LongConsumer hook) {
		this.delayedTimerHook = hook;
	}

	List<Job<T>> restoreAll(List<String> ids, List<String> datas) {
		List<Job<T>> result = new ArrayList<>();
		for (int i = 0; i < ids.size(); i++) {
			if (datas.get(i) != null) {
				result.addLast(codec.fromJson(this, ids.get(i), datas.get(i)));
			}
		}
		return result;
	}
}
