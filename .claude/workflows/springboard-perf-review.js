export const meta = {
  name: 'springboard-perf-review',
  description: 'Measured review of springboard for performance, memory, GC and thread safety; every finding reproduced by an independent verifier',
  whenToUse: 'Before a springboard release, after a Spring Boot / Jetty / Hikari / Log4j upgrade, or after changing defaults. Pass args to keep the handled / declined / open lists current.',
  phases: [
    { title: 'Review', detail: 'one reviewer per area; findings must be measured' },
    { title: 'Verify', detail: 'one verifier per area reproduces or refutes each finding' },
  ],
}

// args (all optional):
//   repo      absolute path of the springboard checkout (default: the session's working directory)
//   scratch   directory for reproductions, outside the repo (pass the session scratchpad)
//   handled   fixed issues: reviewers re-report one only if the fix is wrong, with a measurement
//   declined  issues the owner decided not to fix: reviewers skip them
//   open      known, not yet fixed: reviewers re-report one only with new evidence or a worse impact
// Keep the lists current: when an open item is fixed, move it to handled.
const A = args || {}
const REPO = A.repo || 'the current working directory (the springboard checkout)'
const SCRATCH = A.scratch || '/tmp/springboard-perf-review'

const HANDLED = A.handled || [
  "@Async on Boot's applicationTaskExecutor with MdcTaskDecorator (no springboard Executor bean)",
  'Promise.all fail-fast with interrupts',
  'log ring buffer 256K slots + Discard below WARN',
  'ConsoleAppender per-event flush (Log4j hard-codes it)',
  'reader Hikari pool bound from spring.datasource.hikari.* and started eagerly',
  'MDC restored on async/error redispatch',
  'GlobalExceptionInterceptor disconnect / framework 5xx / any status code',
  'springdoc.allowed-locales=en',
  'duplicate trace_id/span_id in JSON log lines',
  'MDC header values capped at 256 chars',
  'no stack trace on 4xx SpringboardException; template fallback',
  'MetricsClient null tag value',
  'scheduler decorator composed with TaskDecorator beans',
  'paging bounds on BaseRequest (l<=100, o>=0)',
  'reader health reports UNKNOWN instead of DOWN',
  'reader statement_timeout 25s',
  'Hikari leak detection off by default',
  'pool waits: writer connection-timeout 5 s, reader 2 s, reader validation-timeout 1 s',
  'reader health probe capped at 1 s, one probe at a time',
  'writer socket timeout 300 s, Flyway connections exempt',
  'log ring buffer cut to 64K slots (~40 MB once wrapped)',
  'request body capped at 2 MB (Jetty SizeLimitHandler; chunked over the cap is a 400)',
  'Jetty server.jetty.threads.max 10000 on virtual threads (measured sweep 200-10000)',
  'one RequestContextFilter (springboard web auto-config runs before WebMvcAutoConfiguration)',
  'DEBUG body logging cut to the first 2 KB',
  'Jetty idle timeout 65 s (> ALB 60 s)',
  'fail_on_pagination_over_collection_fetch and in_clause_parameter_padding on',
  'docs corrected: WARN/ERROR are lost too once the log ring is full (Log4j 2.26 discards every level)',
]

const DECLINED = A.declined || [
  'client IP from left-most Forwarded (design pending)',
  'HTTP percentiles histogram bucket count (decision pending)',
  'Lombok in the fat jar', 'projection p-list cap', 'Pagination.total is Integer', '@Version Integer overflow',
  '%xEx in non-prod profiles', 'MetricsClient per-call allocation', 'DEBUG-only regex compile in body logging',
  'OpenAPI 3.0 model converter in a 3.1 spec', 'projection FilterProvider overwrite',
  'Promise.runAsync not drained on shutdown', 'Promise.all has no timeout overload',
  'CurrencyUtil.toMinor on a huge-exponent BigDecimal (internal use only)',
  'server.jetty.max-connections not defaulted: set per environment at ~4 per MB of heap (measured, documented in web.md)',
]

const OPEN = A.open || [
  '@Scheduled fixed-rate/cron jobs overlap themselves on SimpleAsyncTaskScheduler, no concurrency limit',
  'Promise.runAsync / Promise.all / @Async have no concurrency limit',
  'writer health probe waits in the pool queue under saturation (probes should use /health/liveness and /readiness)',
  'client 4xx logged at WARN (no measurable cost; WARN is not loss-proof either)',
  'OpenAPI headers/error responses inlined per operation', 'documented Dao paging is OFFSET-based',
]

const bullets = xs => xs.map(x => `  - ${x}`).join('\n')

const CONTEXT = `
Repo: ${REPO}. Do NOT switch branches. Springboard is the base framework every service parents on: Spring Boot
4.x, Spring Framework 7.x, Java 25, Jetty 12, Log4j 2 async (AsyncLoggerContextSelector, LMAX Disruptor),
Jackson 3 (tools.jackson.*), HikariCP, pgjdbc, Hibernate 7, Micrometer + Prometheus. Read build/pom.xml for the
exact versions. spring.threads.virtual.enabled=true by default, so Jetty requests, @Async and @Scheduled run on
virtual threads. Assume a production service at high throughput (thousands of requests/s per pod, many pods,
long uptime). Modules: core/ (always present), web/ (HTTP), jpa/ (Postgres + reader/writer routing). Intended
behaviour: artifacts/architecture.md, core.md, web.md, jpa.md, DECISIONS.md. Library jars are in
~/.m2/repository (unzip + javap, or *-sources.jar). JDK: $HOME/.sdkman/candidates/java/current. Docker is
available for Testcontainers / throwaway Postgres.

INHERITED DEFAULTS ARE IN SCOPE. The worst problems are often not in a line of our code but in a default we turn
on (virtual threads) meeting a default we leave unset. For your area, check what springboard sets AND what it
leaves to Spring Boot / Jetty / Hikari / pgjdbc / Hibernate / Jackson / Log4j defaults: server thread and
connection limits, timeouts (connect, acquire, socket, statement, idle), pool waits, scheduler and executor
behaviour and limits, parser and body-size limits, buffer sizes and what they retain, health and metrics cost.
Interactions across modules count (e.g. a jpa timeout x the web request cap): follow them into other modules.
Treat request inputs as possibly hostile (huge numbers, huge bodies, many distinct values).

MEASURE, DON'T THEORISE. A finding needs a measurement you ran yourself: a reproduction, benchmark, heap/
allocation measurement, EXPLAIN ANALYZE, or a real Spring Boot app built from this repo's classes
(core/target/classes etc.; run ./mvnw -q install -DskipTests first if they are missing). Put the exact command and
its output in "measurement". Where a measurement is genuinely impossible here (e.g. a load-balancer race), you may
report it with measured=false, but say why it can't be measured; such findings are reported separately as
unmeasured. Library-source reading supports a finding; it does not replace a measurement.

RULES:
- Read-only on the repo: never edit, create or delete files under ${REPO}, never git commit/checkout/stash.
  Scratch work only under ${SCRATCH}/<your-dir>/.
- Every finding cites file:line in our code (or the property springboard leaves unset) and a concrete failure
  scenario with magnitude.
- No style, naming or doc nits; no pure correctness issues unless they also hurt performance, memory,
  throughput, scalability, thread safety, GC or availability.

ALREADY FIXED: re-report only if the current code still has the problem, with a measurement showing it:
${bullets(HANDLED)}
DECLINED BY THE OWNER: skip:
${bullets(DECLINED)}
KNOWN AND OPEN: re-report only with new evidence or a worse impact than described:
${bullets(OPEN)}
`

const AREAS = [
  { key: 'core-runtime',
    files: 'core/src/main/java/com/springboard/config/*, context/*, utils/Promise.java, utils/IdGenerator.java, metrics/MetricsClient.java, core/src/main/resources/log4j2-spring.xml, log4j2.component.properties, META-INF/*',
    focus: 'virtual threads vs ThreadLocals and pinning, executor and scheduler behaviour and limits (applicationTaskExecutor, SimpleAsyncTaskScheduler), unbounded thread creation, MDC copying cost, ULID generation, Disruptor wait strategy CPU, async logger memory (cold and after the ring wraps), shutdown behaviour, anything retained forever.' },
  { key: 'core-types',
    files: 'core/src/main/java/com/springboard/data/*, domain/*, exception/*, utils/DefaultObjectMapper.java, CurrencyUtil.java, SupportedCurrency.java, build/pom.xml, core/pom.xml',
    focus: 'allocation and GC per request (envelopes, exceptions, BigDecimal math), worst-case cost on hostile inputs (huge exponents, huge strings), shared ObjectMapper thread safety and caches, Jackson read constraints, MapStruct cost, classpath bloat that costs startup or RAM.' },
  { key: 'web-request-path',
    files: 'web/src/main/java/com/springboard/web/interceptor/*, context/RequestContext.java, APIEndpointLogger.java, SpringboardWebAutoConfiguration.java, SpringboardWebDefaultsEnvironmentPostProcessor.java, web/pom.xml',
    focus: 'per-request filter cost, request-scoped proxies, Jetty under virtual threads (VirtualThreadPool limits, max connections, header/body limits, idle timeouts, graceful shutdown), request-body size limits, logging volume per request and its effect on the ring buffer, metrics cardinality, anything that blocks or serializes requests. Build and drive a real app to measure.' },
  { key: 'web-projection-openapi',
    files: 'web/src/main/java/com/springboard/web/projection/*, web/src/main/java/com/springboard/web/openapi/*, Jackson customisation in SpringboardWebAutoConfiguration.java',
    focus: 'per-response projection cost and serializer caching, request-body advice cost, OpenAPI build and per-request /v3/api-docs cost, memory held, locks, anything that grows with distinct inputs.' },
  { key: 'jpa',
    files: 'jpa/src/main/java/com/springboard/jpa/**, jpa/pom.xml, Dao patterns documented in artifacts/jpa.md and artifacts/example-service.md',
    focus: 'pool sizing and every Hikari/pgjdbc timeout vs virtual-thread concurrency and the Jetty request cap, behaviour during reader and writer outages (stopped, hung, slow) measured against real Postgres with springboard defaults (not test overrides), health probe latency and its effect on load balancers, routing overhead and thread safety, Hibernate settings (batching, fetch, plan cache, IN lists, pagination guardrails), documented paging patterns at large offsets, metrics cost per scrape.' },
]

const FINDINGS = {
  type: 'object',
  properties: {
    findings: {
      type: 'array',
      items: {
        type: 'object',
        properties: {
          id: { type: 'string', description: 'area key + number, e.g. jpa-3' },
          title: { type: 'string' },
          severity: { type: 'string', enum: ['high', 'medium', 'low'] },
          category: { type: 'string', enum: ['performance', 'throughput', 'scalability', 'memory', 'gc', 'thread-safety', 'latency', 'availability', 'startup'] },
          location: { type: 'string', description: 'file:line in our code, or the property springboard leaves unset' },
          claim: { type: 'string' },
          failure_scenario: { type: 'string', description: 'load/inputs -> what goes wrong, with magnitude' },
          measured: { type: 'boolean', description: 'true only if you ran a measurement of the claimed effect' },
          measurement: { type: 'string', description: 'exact commands and their output; or, when measured=false, why it cannot be measured here' },
          library_evidence: { type: 'string', description: 'library classes/methods read (supporting evidence)' },
          suggested_fix: { type: 'string' },
        },
        required: ['id', 'title', 'severity', 'category', 'location', 'claim', 'failure_scenario', 'measured', 'measurement', 'library_evidence', 'suggested_fix'],
      },
    },
    checked_and_fine: { type: 'array', items: { type: 'string' }, description: 'examined and found OK, with the measurement where you took one' },
  },
  required: ['findings', 'checked_and_fine'],
}

const VERDICTS = {
  type: 'object',
  properties: {
    verdicts: {
      type: 'array',
      items: {
        type: 'object',
        properties: {
          id: { type: 'string' },
          verdict: { type: 'string', enum: ['CONFIRMED', 'PLAUSIBLE', 'REFUTED'] },
          severity: { type: 'string', enum: ['high', 'medium', 'low'], description: 'your corrected severity' },
          reproduced: { type: 'boolean', description: 'true only if you ran your own measurement, separate from the reviewer\'s' },
          measurement: { type: 'string', description: 'your commands and output, or why you could not measure' },
          reasoning: { type: 'string' },
        },
        required: ['id', 'verdict', 'severity', 'reproduced', 'measurement', 'reasoning'],
      },
    },
  },
  required: ['verdicts'],
}

const reviewPrompt = a => `${CONTEXT}
You are the reviewer for area "${a.key}". Scratch dir: ${SCRATCH}/${a.key}/ (create it).
Files in scope: ${a.files}
Follow anything these touch (callers in other modules, the auto-configuration that wires them, library code they
call, defaults they inherit) when it matters for a finding.
Review for performance, throughput, scalability, memory/RAM, GC, thread safety and availability.
Look especially at: ${a.focus}
Severity by production impact at scale: high = outage, OOM, unbounded growth, data race, or a large throughput/
latency loss on a hot path; medium = measurable cost on a hot path or a risk under realistic load; low = small
cost or edge case. Also list what you checked and found fine.`

const verifyPrompt = (a, findings) => `${CONTEXT}
You are the adversarial verifier for area "${a.key}". Scratch dir: ${SCRATCH}/${a.key}-verify/ (create it).
Try hard to REFUTE each finding below. For each one, write and run your OWN reproduction or measurement, separate
from the reviewer's (do not just re-run their script). Use springboard's real defaults (the *DefaultsEnvironmentPostProcessor
classes plus Spring Boot defaults), not test overrides. Check the magnitude and whether something else already
handles it.
CONFIRMED requires reproduced=true. If you could not measure it, the best verdict is PLAUSIBLE, and say why.
REFUTED = wrong, already handled, or negligible. Correct the severity if needed.
Return exactly one verdict per finding id.

FINDINGS:
${JSON.stringify(findings, null, 2)}`

const results = await pipeline(
  AREAS,
  a => agent(reviewPrompt(a), { label: `review:${a.key}`, phase: 'Review', schema: FINDINGS }),
  (review, a) => {
    if (!review) return { area: a.key, error: 'reviewer failed' }
    if (!review.findings.length) return { area: a.key, findings: [], verdicts: [], checked_and_fine: review.checked_and_fine }
    return agent(verifyPrompt(a, review.findings), { label: `verify:${a.key}`, phase: 'Verify', schema: VERDICTS, effort: 'high' })
      .then(v => ({ area: a.key, findings: review.findings, verdicts: v ? v.verdicts : [], checked_and_fine: review.checked_and_fine }),
            e => ({ area: a.key, findings: review.findings, verdicts: [], verifyError: e.message, checked_and_fine: review.checked_and_fine }))
  },
)

const merged = []
for (const r of results.filter(Boolean)) {
  for (const f of (r.findings || [])) {
    const v = (r.verdicts || []).find(x => x.id === f.id) || null
    let bucket
    if (!v) bucket = 'unverified'
    else if (v.verdict === 'REFUTED') bucket = 'refuted'
    else if (v.verdict === 'CONFIRMED' && v.reproduced && f.measured) bucket = 'measured_twice'
    else if (f.measured || v.reproduced) bucket = 'measured_once'
    else bucket = 'unmeasured'
    merged.push({ area: r.area, bucket, severity: v ? v.severity : f.severity, finding: f, verdict: v })
  }
}
const order = { high: 0, medium: 1, low: 2 }
merged.sort((x, y) => order[x.severity] - order[y.severity])
const count = b => merged.filter(m => m.bucket === b).length
log(`measured twice: ${count('measured_twice')}, measured once: ${count('measured_once')}, unmeasured: ${count('unmeasured')}, unverified: ${count('unverified')}, refuted: ${count('refuted')}`)
const failed = results.filter(r => r && (r.error || r.verifyError)).map(r => `${r.area}: ${r.error || r.verifyError}`)
if (failed.length) log(`agents that failed: ${failed.join('; ')}`)

return {
  summary: { measured_twice: count('measured_twice'), measured_once: count('measured_once'), unmeasured: count('unmeasured'), unverified: count('unverified'), refuted: count('refuted'), failed },
  findings: merged,
  checked_and_fine: results.filter(Boolean).map(r => ({ area: r.area, items: r.checked_and_fine || [] })),
}
