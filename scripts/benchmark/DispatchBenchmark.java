package local.ambience;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.lang.reflect.Method;
import java.util.*;
import java.util.concurrent.*;
import org.flywaydb.core.Flyway;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.core.env.*;
import org.springframework.core.io.support.ResourcePropertySource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Measures the real dispatch method against isolated PostgreSQL data without ASR network I/O. */
public class DispatchBenchmark {
  /**
   * Runs warmup and repeated measurements; drops only its randomly named benchmark schema.
   *
   * @param args unused
   * @throws Exception if setup, dispatch, verification or cleanup fails
   */
  public static void main(String[] args) throws Exception {
    String schema = "bench_dispatch_" + UUID.randomUUID().toString().replace("-", "");
    HikariConfig config = new HikariConfig();
    config.setJdbcUrl("jdbc:postgresql://127.0.0.1:55432/postgres?currentSchema=" + schema);
    config.setUsername("ambience");
    config.setMaximumPoolSize(8);
    try (HikariDataSource ds = new HikariDataSource(config)) {
      JdbcTemplate db = new JdbcTemplate(ds);
      db.execute("CREATE SCHEMA " + schema);
      try {
        Flyway.configure().dataSource(ds).schemas(schema).load().migrate();
        run(ds, 1, 100, "warmup");
        run(ds, 4, 100, "warmup");
        for (int round = 1; round <= 3; round++) {
          for (int threads : round % 2 == 1 ? new int[] {1, 4} : new int[] {4, 1}) {
            run(ds, threads, 500, "round-" + round);
          }
        }
        run(ds, 1, 2000, "larger-queue");
        run(ds, 4, 2000, "larger-queue");
      } finally {
        db.execute("DROP SCHEMA " + schema + " CASCADE");
      }
    }
  }

  /**
   * Seeds a 90% six-chunk / 10% twenty-four-chunk workload and invokes actual admission code.
   *
   * @param ds pooled database connections, matching the application's default pool size
   * @param threads number of simultaneous hash-partitioned admission callers
   * @param jobs number of jobs initially queued; all are ready before measurement
   * @param label reporting label; warmup rows are excluded from conclusions
   * @throws Exception if dispatch fails or completed counts and released capacity do not match
   */
  private static void run(HikariDataSource ds, int threads, int jobs, String label)
      throws Exception {
    JdbcTemplate db = new JdbcTemplate(ds);
    db.execute("TRUNCATE job_chunks, jobs, asr_slots, asr_capacity");
    db.update(
        "INSERT INTO jobs(user_id,status) SELECT i::text, 'pending' FROM"
            + " generate_series(1,?) i",
        jobs);
    db.execute(
        "INSERT INTO job_chunks(job_id,chunk_index,audio_uri) SELECT j.id, n-1, 'benchmark' FROM"
            + " jobs j CROSS JOIN LATERAL generate_series(1, CASE WHEN j.user_id::int % 10=0 THEN"
            + " 24 ELSE 6 END) n");
    db.execute("ANALYZE jobs");
    db.execute("ANALYZE job_chunks");
    StandardEnvironment env = new StandardEnvironment();
    env.getPropertySources().addLast(new ResourcePropertySource("classpath:ambience.properties"));
    env.getPropertySources()
        .addFirst(
            new MapPropertySource(
                "benchmark",
                Map.of(
                    "ambience.dispatcher-threads",
                    threads,
                    "ambience.global-quota",
                    100,
                    "ambience.local-quota",
                    100)));
    ApplicationSettings settings =
        Binder.get(env).bind("ambience", ApplicationSettings.class).get();
    TransactionTemplate tx = new TransactionTemplate(new DataSourceTransactionManager(ds));
    TranscriptionDao dao = new TranscriptionDao(db, tx, settings);
    AsrCapacityDao capacity = new AsrCapacityDao(db, tx);
    capacity.configure(100);
    AsrClient client =
        new AsrClient(null, settings) {
          /**
           * @param path ignored fixture URI @return immediate success without an HTTP request
           */
          @Override
          public Response transcribe(String path) {
            return new Response(200, "benchmark text");
          }
        };
    ExecutorService tasks = Executors.newVirtualThreadPerTaskExecutor();
    ScheduledExecutorService timers = Executors.newSingleThreadScheduledExecutor();
    Dispatcher dispatcher = new Dispatcher(dao, settings, capacity, client, tasks, timers);
    Method dispatch = Dispatcher.class.getDeclaredMethod("dispatchOne", int.class);
    dispatch.setAccessible(true);
    List<Long> timings = Collections.synchronizedList(new ArrayList<>());
    CountDownLatch ready = new CountDownLatch(threads);
    CountDownLatch start = new CountDownLatch(1);
    try (ExecutorService callers = Executors.newFixedThreadPool(threads)) {
      List<Future<?>> pending = new ArrayList<>();
      for (int i = 0; i < threads; i++) {
        int partition = i;
        int count =
            db.queryForObject(
                "SELECT count(*) FROM job_chunks WHERE mod(dispatch_hash,?)=?",
                Integer.class,
                threads,
                i);
        pending.add(
            callers.submit(
                () -> {
                  ready.countDown();
                  start.await();
                  for (int n = 0; n < count; n++) {
                    long before = System.nanoTime();
                    if (!(Boolean) dispatch.invoke(dispatcher, partition))
                      throw new IllegalStateException("Unexpected empty dispatch");
                    timings.add(System.nanoTime() - before);
                  }
                  return null;
                }));
      }
      ready.await();
      long before = System.nanoTime();
      start.countDown();
      for (Future<?> task : pending) task.get();
      double dispatchSeconds = (System.nanoTime() - before) / 1e9;
      tasks.shutdown();
      if (!tasks.awaitTermination(60, TimeUnit.SECONDS))
        throw new IllegalStateException("Completion timeout");
      int completed =
          db.queryForObject(
              "SELECT count(*) FROM job_chunks WHERE status='completed' AND attempt_count=1",
              Integer.class);
      int completedJobs =
          db.queryForObject("SELECT count(*) FROM jobs WHERE status='completed'", Integer.class);
      if (completed != timings.size() || completedJobs != jobs || capacity.occupied() != 0)
        throw new IllegalStateException("Verification failed");
      Collections.sort(timings);
      double mean = timings.stream().mapToLong(Long::longValue).average().orElseThrow() / 1e6;
      System.out.printf(
          Locale.ROOT,
          "RESULT label=%s threads=%d jobs=%d chunks=%d seconds=%.3f throughput=%.2f mean_ms=%.3f"
              + " p50_ms=%.3f p95_ms=%.3f p99_ms=%.3f verified=true%n",
          label,
          threads,
          jobs,
          timings.size(),
          dispatchSeconds,
          timings.size() / dispatchSeconds,
          mean,
          percentile(timings, .50),
          percentile(timings, .95),
          percentile(timings, .99));
    } finally {
      tasks.close();
      timers.shutdownNow();
    }
  }

  /**
   * @param values sorted nanosecond durations @param quantile fractional rank @return milliseconds
   */
  private static double percentile(List<Long> values, double quantile) {
    return values.get((int) Math.ceil(values.size() * quantile) - 1) / 1e6;
  }
}
