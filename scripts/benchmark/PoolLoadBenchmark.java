package local.ambience;

import com.zaxxer.hikari.*;
import com.zaxxer.hikari.metrics.IMetricsTracker;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.flywaydb.core.Flyway;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.core.env.*;
import org.springframework.core.io.support.ResourcePropertySource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Open-loop 10k-DAU database load experiment; ASR is entirely simulated in this process. */
public class PoolLoadBenchmark {
  /**
   * Runs current-quota and peak-traffic pool comparisons with independent temporary schemas.
   *
   * @param args unused
   * @throws Exception if setup, load generation or cleanup fails
   */
  public static void main(String[] args) throws Exception {
    run("current-quota-average", 8, 100, 10000.0 / 39 / 60, 45, 15);
    run("peak-pool-8", 8, 1000, 10000.0 / 39 / 60 * 3, 120, 30);
    run("peak-pool-16", 16, 1000, 10000.0 / 39 / 60 * 3, 120, 30);
  }

  /** Collects measured connection acquisition latency and timeout counts. */
  static class Metrics implements IMetricsTracker {
    volatile boolean measuring;
    final List<Long> acquire = Collections.synchronizedList(new ArrayList<>());
    final AtomicInteger timeouts = new AtomicInteger();

    /**
     * @param nanos time spent acquiring a pooled connection
     */
    @Override
    public void recordConnectionAcquiredNanos(long nanos) {
      if (measuring) acquire.add(nanos);
    }

    /** Records any connection acquisition timeout, including warmup. */
    @Override
    public void recordConnectionTimeout() {
      timeouts.incrementAndGet();
    }
  }

  /**
   * Constructs a pool with the same connection settings as production except its isolated schema.
   *
   * @param schema temporary schema @param size connection cap @param metrics tracker
   * @return opened datasource
   */
  static HikariDataSource pool(String schema, int size, Metrics metrics) {
    HikariConfig config = new HikariConfig();
    config.setJdbcUrl("jdbc:postgresql://127.0.0.1:55432/postgres?currentSchema=" + schema);
    config.setUsername("ambience");
    config.setMaximumPoolSize(size);
    config.setMetricsTrackerFactory((name, stats) -> metrics);
    return new HikariDataSource(config);
  }

  /**
   * @param db datasource @param settings shared policy @return actual transactional DAO
   */
  static TranscriptionDao dao(HikariDataSource db, ApplicationSettings settings) {
    return new TranscriptionDao(
        new JdbcTemplate(db),
        new TransactionTemplate(new DataSourceTransactionManager(db)),
        settings);
  }

  /**
   * Generates scheduled submissions independently of completion and polls each unfinished job.
   *
   * @param label experiment name @param poolSize cap per API/Worker pool
   * @param quota isolated simulated ASR limit, never applied to the live application
   * @param jobsPerSecond arrival rate @param seconds run duration @param warmup excluded seconds
   * @throws Exception if the experiment cannot finish or a resource cannot be cleaned up
   */
  static void run(
      String label, int poolSize, int quota, double jobsPerSecond, int seconds, int warmup)
      throws Exception {
    String schema = "bench_pool_" + UUID.randomUUID().toString().replace("-", "");
    Metrics workerMetrics = new Metrics(), apiMetrics = new Metrics();
    AtomicBoolean polling = new AtomicBoolean(true);
    AtomicInteger submitted = new AtomicInteger(),
        errors = new AtomicInteger(),
        active = new AtomicInteger(),
        peak = new AtomicInteger();
    AtomicInteger starts = new AtomicInteger(),
        success = new AtomicInteger(),
        failure = new AtomicInteger();
    AtomicInteger workerPendingMax = new AtomicInteger(),
        apiPendingMax = new AtomicInteger(),
        workerActiveMax = new AtomicInteger();
    AtomicInteger pendingSamples = new AtomicInteger(), samples = new AtomicInteger();
    List<Long> submissionTimes = Collections.synchronizedList(new ArrayList<>());
    try (HikariDataSource workerDb = pool(schema, poolSize, workerMetrics);
        HikariDataSource apiDb = pool(schema, poolSize, apiMetrics)) {
      JdbcTemplate db = new JdbcTemplate(workerDb);
      db.execute("CREATE SCHEMA " + schema);
      Dispatcher dispatcher = null;
      ExecutorService requests = Executors.newVirtualThreadPerTaskExecutor();
      ExecutorService tasks = Executors.newVirtualThreadPerTaskExecutor();
      ScheduledExecutorService timers = Executors.newSingleThreadScheduledExecutor();
      ScheduledExecutorService producer = Executors.newSingleThreadScheduledExecutor();
      ScheduledExecutorService monitor = Executors.newSingleThreadScheduledExecutor();
      try {
        Flyway.configure().dataSource(workerDb).schemas(schema).load().migrate();
        StandardEnvironment env = new StandardEnvironment();
        env.getPropertySources()
            .addLast(new ResourcePropertySource("classpath:ambience.properties"));
        env.getPropertySources()
            .addFirst(
                new MapPropertySource(
                    "load",
                    Map.of(
                        "ambience.dispatcher-threads",
                        1,
                        "ambience.global-quota",
                        quota,
                        "ambience.local-quota",
                        quota)));
        ApplicationSettings settings =
            Binder.get(env).bind("ambience", ApplicationSettings.class).get();
        TranscriptionDao workerDao = dao(workerDb, settings), apiDao = dao(apiDb, settings);
        Random random = new Random(20261130);
        AsrClient client =
            new AsrClient(null, settings) {
              /**
               * @param path fixture URI @return simulated response after 5–10 seconds
               */
              @Override
              public Response transcribe(String path) {
                int delay;
                boolean fail;
                synchronized (random) {
                  delay = 5000 + random.nextInt(5001);
                  fail = random.nextDouble() < .05;
                }
                peak.accumulateAndGet(active.incrementAndGet(), Math::max);
                if (workerMetrics.measuring) starts.incrementAndGet();
                try {
                  Thread.sleep(delay);
                } catch (InterruptedException e) {
                  Thread.currentThread().interrupt();
                  throw new IllegalStateException(e);
                } finally {
                  active.decrementAndGet();
                }
                if (workerMetrics.measuring) {
                  if (fail) failure.incrementAndGet();
                  else success.incrementAndGet();
                }
                return new Response(fail ? 500 : 200, fail ? "transient" : "word ".repeat(840));
              }
            };
        dispatcher =
            new Dispatcher(
                workerDao,
                settings,
                new AsrCapacityDao(
                    db, new TransactionTemplate(new DataSourceTransactionManager(workerDb))),
                client,
                tasks,
                timers);
        dispatcher.start();
        long beginning = System.nanoTime();
        AtomicInteger arrival = new AtomicInteger();
        producer.scheduleAtFixedRate(
            () -> {
              int number = arrival.incrementAndGet();
              requests.submit(
                  () -> {
                    try {
                      long before = System.nanoTime();
                      Long id =
                          apiDao.create(
                              "load-" + number % 10000,
                              Collections.nCopies(number % 10 == 0 ? 24 : 6, "benchmark"));
                      submitted.incrementAndGet();
                      if (apiMetrics.measuring) submissionTimes.add(System.nanoTime() - before);
                      while (polling.get()) {
                        Thread.sleep(2000);
                        String status = (String) apiDao.get(id).get("jobStatus");
                        if (status.equals("completed") || status.equals("failed")) break;
                      }
                    } catch (Exception e) {
                      errors.incrementAndGet();
                      e.printStackTrace();
                    }
                  });
            },
            0,
            (long) (1e9 / jobsPerSecond),
            TimeUnit.NANOSECONDS);
        monitor.scheduleAtFixedRate(
            () -> {
              if (!workerMetrics.measuring) return;
              int pending = workerDb.getHikariPoolMXBean().getThreadsAwaitingConnection();
              workerPendingMax.accumulateAndGet(pending, Math::max);
              apiPendingMax.accumulateAndGet(
                  apiDb.getHikariPoolMXBean().getThreadsAwaitingConnection(), Math::max);
              workerActiveMax.accumulateAndGet(
                  workerDb.getHikariPoolMXBean().getActiveConnections(), Math::max);
              if (pending > 0) pendingSamples.incrementAndGet();
              samples.incrementAndGet();
            },
            0,
            100,
            TimeUnit.MILLISECONDS);
        System.out.printf(
            Locale.ROOT,
            "START label=%s pool=%d quota=%d jobs_per_second=%.3f duration=%d warmup=%d%n",
            label,
            poolSize,
            quota,
            jobsPerSecond,
            seconds,
            warmup);
        Map<String, Object> warmSnapshot = null;
        for (int elapsed = 1; elapsed <= seconds; elapsed++) {
          Thread.sleep(1000);
          if (elapsed == warmup) {
            warmSnapshot = snapshot(db);
            workerMetrics.measuring = apiMetrics.measuring = true;
          }
          if (elapsed % 15 == 0)
            System.out.printf(
                "PROGRESS label=%s elapsed=%d active_asr=%d submitted=%d db=%s%n",
                label, elapsed, active.get(), submitted.get(), snapshot(db));
        }
        producer.shutdownNow();
        workerMetrics.measuring = apiMetrics.measuring = false;
        monitor.shutdownNow();
        Map<String, Object> endSnapshot = snapshot(db);
        double measuredSeconds = (System.nanoTime() - beginning) / 1e9 - warmup;
        System.out.printf(
            Locale.ROOT,
            "RESULT label=%s seconds=%.2f arrivals=%d submitted=%d errors=%d starts_per_second=%.2f"
                + " success_per_second=%.2f failed_attempts=%d peak_asr=%d worker_active_max=%d"
                + " worker_pending_max=%d api_pending_max=%d pending_samples=%d/%d warm=%s"
                + " end=%s%n",
            label,
            measuredSeconds,
            arrival.get(),
            submitted.get(),
            errors.get(),
            starts.get() / measuredSeconds,
            success.get() / measuredSeconds,
            failure.get(),
            peak.get(),
            workerActiveMax.get(),
            workerPendingMax.get(),
            apiPendingMax.get(),
            pendingSamples.get(),
            samples.get(),
            warmSnapshot,
            endSnapshot);
        report(label + " worker_acquire", workerMetrics.acquire);
        report(label + " api_acquire", apiMetrics.acquire);
        report(label + " submission", submissionTimes);
        System.out.printf(
            "TIMEOUTS label=%s worker=%d api=%d%n",
            label, workerMetrics.timeouts.get(), apiMetrics.timeouts.get());
        if (quota > 100) {
          long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
          while (System.nanoTime() < deadline
              && db.queryForObject(
                      "SELECT count(*) FROM jobs WHERE status IN ('pending','processing')",
                      Integer.class)
                  > 0) Thread.sleep(500);
          System.out.printf("DRAIN label=%s db=%s%n", label, snapshot(db));
        }
      } finally {
        polling.set(false);
        producer.shutdownNow();
        monitor.shutdownNow();
        requests.close();
        if (dispatcher != null) dispatcher.stop();
        tasks.close();
        timers.shutdownNow();
        db.execute("DROP SCHEMA " + schema + " CASCADE");
      }
    }
  }

  /**
   * @param db temporary schema database @return durable queue and completion counts
   */
  static Map<String, Object> snapshot(JdbcTemplate db) {
    return db.queryForMap(
        "SELECT count(*) AS total, count(*) FILTER(WHERE status IN ('pending','retry_wait')) AS"
            + " queued, count(*) FILTER(WHERE status='processing') AS processing, count(*)"
            + " FILTER(WHERE status='completed') AS completed, count(*) FILTER(WHERE"
            + " status='failed') AS failed FROM job_chunks");
  }

  /**
   * @param label metric name @param durations sampled nanoseconds; prints mean and tail latency
   */
  static void report(String label, List<Long> durations) {
    List<Long> sorted;
    synchronized (durations) {
      sorted = new ArrayList<>(durations);
    }
    Collections.sort(sorted);
    if (sorted.isEmpty()) return;
    System.out.printf(
        Locale.ROOT,
        "LATENCY metric=%s n=%d mean_ms=%.4f p95_ms=%.4f p99_ms=%.4f max_ms=%.4f%n",
        label,
        sorted.size(),
        sorted.stream().mapToLong(Long::longValue).average().orElseThrow() / 1e6,
        sorted.get((int) Math.ceil(sorted.size() * .95) - 1) / 1e6,
        sorted.get((int) Math.ceil(sorted.size() * .99) - 1) / 1e6,
        sorted.getLast() / 1e6);
  }
}
