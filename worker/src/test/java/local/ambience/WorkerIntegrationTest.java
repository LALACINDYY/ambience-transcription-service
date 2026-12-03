package local.ambience;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.core.env.*;
import org.springframework.core.io.support.ResourcePropertySource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;
import org.springframework.transaction.support.TransactionTemplate;

/** Real PostgreSQL, HTTP transport and two independent worker schedulers in an isolated schema. */
@EnabledIfEnvironmentVariable(named = "TEST_DATABASE", matches = "true")
class WorkerIntegrationTest {
  /**
   * Two workers share capacity, execute concurrently, retry once and drain on shutdown.
   *
   * @throws Exception if infrastructure setup or a bounded wait fails
   */
  @Test
  void twoWorkersRespectSharedQuotaAndCompleteRetries() throws Exception {
    String schema = "test_worker_" + UUID.randomUUID().toString().replace("-", "");
    var ds =
        new DriverManagerDataSource(
            System.getenv()
                    .getOrDefault("TEST_DATABASE_URL", "jdbc:postgresql://127.0.0.1:55432/postgres")
                + "?currentSchema="
                + schema,
            System.getenv().getOrDefault("TEST_DATABASE_USER", "ambience"),
            System.getenv().getOrDefault("TEST_DATABASE_PASSWORD", ""));
    var db = new JdbcTemplate(ds);
    db.execute("CREATE SCHEMA " + schema);
    var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    var httpTasks = Executors.newVirtualThreadPerTaskExecutor();
    server.setExecutor(httpTasks);
    var firstTwo = new CountDownLatch(2);
    var allowResponses = new CountDownLatch(1);
    var active = new AtomicInteger();
    var peak = new AtomicInteger();
    var attempts = new ConcurrentHashMap<String, AtomicInteger>();
    server.createContext(
        "/get-asr-output",
        exchange -> {
          String path =
              java.net.URLDecoder.decode(
                  exchange.getRequestURI().getRawQuery().substring(5), StandardCharsets.UTF_8);
          int attempt =
              attempts.computeIfAbsent(path, key -> new AtomicInteger()).incrementAndGet();
          peak.accumulateAndGet(active.incrementAndGet(), Math::max);
          firstTwo.countDown();
          try {
            if (!allowResponses.await(10, TimeUnit.SECONDS))
              throw new AssertionError("response gate timed out");
            byte[] body =
                new com.fasterxml.jackson.databind.ObjectMapper()
                    .writeValueAsBytes(Map.of("path", path, "transcript", path));
            exchange.sendResponseHeaders(
                path.equals("retry") && attempt == 1 ? 500 : 200, body.length);
            exchange.getResponseBody().write(body);
          } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
          } finally {
            active.decrementAndGet();
            exchange.close();
          }
        });
    var dispatchers = new ArrayList<Dispatcher>();
    var transports = new ArrayList<org.apache.hc.client5.http.impl.classic.CloseableHttpClient>();
    try {
      Flyway.configure().dataSource(ds).schemas(schema).load().migrate();
      server.start();
      var env = new StandardEnvironment();
      env.getPropertySources().addLast(new ResourcePropertySource("classpath:ambience.properties"));
      env.getPropertySources()
          .addFirst(
              new MapPropertySource(
                  "test",
                  Map.of(
                      "ambience.global-quota",
                      2,
                      "ambience.local-quota",
                      2,
                      "ambience.asr-url",
                      "http://127.0.0.1:" + server.getAddress().getPort(),
                      "ambience.poll-min-ms",
                      10,
                      "ambience.poll-max-ms",
                      20,
                      "ambience.retry-base-ms",
                      10,
                      "ambience.retry-jitter-ms",
                      0)));
      var settings = Binder.get(env).bind("ambience", ApplicationSettings.class).get();
      var tx = new TransactionTemplate(new DataSourceTransactionManager(ds));
      var dao = new TranscriptionDao(db, tx, settings);
      var capacity = new AsrCapacityDao(db, tx);
      Long id = dao.create("alex", List.of("first", "retry", "third", "fourth"));
      var config = new WorkerConfiguration();
      for (int i = 0; i < 2; i++) {
        var transport = config.asrHttpClient(settings);
        transports.add(transport);
        var dispatcher =
            new Dispatcher(
                dao,
                settings,
                capacity,
                new AsrClient(transport, settings),
                config.tasks(),
                config.timers());
        dispatchers.add(dispatcher);
        dispatcher.start();
      }
      assertTrue(firstTwo.await(10, TimeUnit.SECONDS), "two ASR calls should overlap");
      assertEquals(2, capacity.occupied());
      assertEquals(
          2,
          db.queryForObject(
              "SELECT count(*) FROM job_chunks WHERE status='pending'", Integer.class));
      allowResponses.countDown();
      await()
          .atMost(Duration.ofSeconds(10))
          .untilAsserted(
              () -> {
                assertEquals("completed", dao.get(id).get("jobStatus"));
                assertEquals("first\nretry\nthird\nfourth", dao.get(id).get("transcriptText"));
                assertTrue(
                    dispatchers.stream().allMatch(d -> d.capacity().get("active").equals(0)));
              });
      for (var dispatcher : dispatchers) dispatcher.stop();
      assertEquals(0, capacity.occupied());
      assertEquals(2, peak.get());
      assertEquals(2, attempts.get("retry").get());
      assertEquals(1, attempts.get("first").get());
      assertEquals(1, attempts.get("third").get());
      assertEquals(1, attempts.get("fourth").get());
      assertTrue(dispatchers.stream().allMatch(d -> d.capacity().get("localAvailable").equals(2)));
    } finally {
      allowResponses.countDown();
      for (var dispatcher : dispatchers) dispatcher.stop();
      server.stop(0);
      httpTasks.shutdownNow();
      for (var transport : transports) transport.close();
      db.execute("DROP SCHEMA " + schema + " CASCADE");
    }
  }
}
