package local.ambience;

import static org.junit.jupiter.api.Assertions.*;

import java.util.*;
import java.util.concurrent.*;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

@EnabledIfEnvironmentVariable(named = "TEST_DATABASE", matches = "true")
@Timeout(30)
class TranscriptionDaoTest {
  TranscriptionDao transcriptionDao;
  JdbcTemplate db;
  String schema;

  /**
   * Creates an isolated PostgreSQL schema, applies migrations and constructs the DAO.
   *
   * <p>Runs only when TEST_DATABASE is true. Each test uses a random schema in the local postgres
   * database so its rows cannot interfere with the running application's public schema.
   */
  @BeforeEach
  void setup() throws Exception {
    schema = "test_" + UUID.randomUUID().toString().replace("-", "");
    var ds =
        new DriverManagerDataSource(
            System.getenv()
                    .getOrDefault("TEST_DATABASE_URL", "jdbc:postgresql://127.0.0.1:55432/postgres")
                + "?currentSchema="
                + schema,
            System.getenv().getOrDefault("TEST_DATABASE_USER", "ambience"),
            System.getenv().getOrDefault("TEST_DATABASE_PASSWORD", ""));
    db = new JdbcTemplate(ds);
    db.execute("CREATE SCHEMA " + schema);
    Flyway.configure().dataSource(ds).schemas(schema).load().migrate();
    transcriptionDao =
        new TranscriptionDao(
            db, new TransactionTemplate(new DataSourceTransactionManager(ds)), settings(Map.of()));
  }

  /**
   * Drops this test's temporary schema and its objects after execution.
   *
   * <p>Leaves application data and other tests' schemas unchanged.
   */
  @AfterEach
  void cleanup() {
    if (db != null) db.execute("DROP SCHEMA " + schema + " CASCADE");
  }

  /** Verifies that one invalid chunk causes both the job and all chunk inserts to roll back. */
  @Test
  void submissionRollsBackEntireJob() {
    assertThrows(Exception.class, () -> transcriptionDao.create("u", Arrays.asList("a", null)));
    assertEquals(0, db.queryForObject("SELECT count(*) FROM jobs", Integer.class));
    assertEquals(0, db.queryForObject("SELECT count(*) FROM job_chunks", Integer.class));
  }

  /**
   * Verifies generation fencing and terminal failure after three expired claims.
   *
   * <p>Late results from both superseded and terminal attempts must leave stored state unchanged.
   */
  @Test
  void staleGenerationCannotOverwriteAndTimeoutExhausts() {
    Long id = transcriptionDao.create("u", List.of("a"));
    var first = transcriptionDao.claim(1).getFirst();
    expire(id);
    transcriptionDao.sweep();
    var second = transcriptionDao.claim(1).getFirst();
    assertEquals(2, second.attempt());
    transcriptionDao.outcome(first, "stale", null, false, 0, false);
    assertEquals("processing", db.queryForObject("SELECT status FROM job_chunks", String.class));
    expire(id);
    transcriptionDao.sweep();
    var third = transcriptionDao.claim(1).getFirst();
    assertEquals(3, third.attempt());
    expire(id);
    transcriptionDao.sweep();
    transcriptionDao.outcome(third, "late", null, false, 0, false);
    assertEquals("failed", transcriptionDao.get(id).get("jobStatus"));
  }

  /**
   * Verifies that concurrent claimers receive distinct chunks and concurrent outcomes finalize one
   * correctly ordered transcript.
   *
   * @throws Exception if a submitted claim or outcome task fails or the test is interrupted
   */
  @Test
  void concurrentClaimsAreDisjointAndFinalizationIsOrdered() throws Exception {
    Long id = transcriptionDao.create("u", List.of("a", "b", "c", "d"));
    try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
      var a = pool.submit(() -> transcriptionDao.claim(2));
      var b = pool.submit(() -> transcriptionDao.claim(2));
      var chunks = new ArrayList<TranscriptionDao.Chunk>();
      chunks.addAll(a.get());
      chunks.addAll(b.get());
      assertEquals(4, chunks.size());
      assertEquals(4, chunks.stream().map(TranscriptionDao.Chunk::index).distinct().count());
      var results = new ArrayList<Future<?>>();
      for (var c : chunks)
        results.add(
            pool.submit(
                () -> transcriptionDao.outcome(c, "chunk" + c.index(), null, false, 0, false)));
      for (var result : results) result.get();
    }
    assertEquals("completed", transcriptionDao.get(id).get("jobStatus"));
    assertEquals(
        Map.of("a", "completed", "b", "completed", "c", "completed", "d", "completed"),
        transcriptionDao.get(id).get("chunkStatuses"));
    var details = (List<Map<String, Object>>) transcriptionDao.get(id).get("chunks");
    assertEquals(
        List.of("a", "b", "c", "d"), details.stream().map(c -> c.get("audioPath")).toList());
    assertEquals("chunk0\nchunk1\nchunk2\nchunk3", transcriptionDao.get(id).get("transcriptText"));
  }

  /**
   * Loads the same central defaults as production with optional test overrides.
   *
   * @param overrides properties that differ for this test
   * @return bound and validated application settings
   * @throws Exception if the shared configuration cannot be read
   */
  ApplicationSettings settings(Map<String, Object> overrides) throws Exception {
    var environment = new org.springframework.core.env.StandardEnvironment();
    environment
        .getPropertySources()
        .addLast(
            new org.springframework.core.io.support.ResourcePropertySource(
                "classpath:ambience.properties"));
    environment
        .getPropertySources()
        .addFirst(new org.springframework.core.env.MapPropertySource("testOverrides", overrides));
    return org.springframework.boot.context.properties.bind.Binder.get(environment)
        .bind("ambience", ApplicationSettings.class)
        .get();
  }

  /**
   * Verifies configurable budgets above the old three-attempt database constraint.
   *
   * @throws Exception if configuration loading fails
   */
  @Test
  void configurableAttemptBudgetAndRecoveryTimeout() throws Exception {
    var policy =
        settings(Map.of("ambience.max-attempts", 5, "ambience.processing-timeout-ms", 60000));
    var dao = new TranscriptionDao(db, transcriptionDao.tx(), policy);
    Long id = dao.create("custom-policy", List.of("audio"));
    for (int attempt = 1; attempt <= 5; attempt++) {
      var chunk = dao.claim(1).getFirst();
      assertEquals(attempt, chunk.attempt());
      expire(id);
      dao.sweep();
      assertEquals("processing", db.queryForObject("SELECT status FROM job_chunks", String.class));
      db.update("UPDATE job_chunks SET processing_started_at=now()-interval '61 seconds'");
      dao.sweep();
      assertEquals(
          attempt == 5 ? "failed" : "retry_wait",
          db.queryForObject("SELECT status FROM job_chunks", String.class));
    }
  }

  /**
   * Verifies concurrency above 100, mutual exclusion and safe capacity changes.
   *
   * @throws Exception if a concurrent reservation fails
   */
  @Test
  void sharedCapacityScalesWithoutOverAdmission() throws Exception {
    var capacity = new AsrCapacityDao(db, transcriptionDao.tx());
    var policy = settings(Map.of("ambience.global-quota", 150));
    assertEquals(150, policy.localQuota());
    capacity.configure(policy.globalQuota());
    var reservations = new ArrayList<Integer>();
    try (var pool = Executors.newFixedThreadPool(8)) {
      var pending = new ArrayList<Future<Optional<Integer>>>();
      for (int i = 0; i < 180; i++) {
        pending.add(pool.submit(() -> capacity.reserve("test-owner")));
      }
      for (var future : pending) {
        future.get().ifPresent(reservations::add);
      }
    }
    assertEquals(150, reservations.size());
    assertEquals(150, new HashSet<>(reservations).size());
    assertEquals(150, capacity.occupied());
    assertThrows(IllegalStateException.class, () -> capacity.configure(200));
    capacity.release(reservations.getFirst(), "wrong-owner");
    assertEquals(150, capacity.occupied());
    for (int slot : reservations) {
      capacity.release(slot, "test-owner");
    }
    capacity.configure(200);
    assertEquals(200, capacity.limit());
    capacity.configure(2);
    assertTrue(capacity.reserve("a").isPresent());
    assertTrue(capacity.reserve("b").isPresent());
    assertTrue(capacity.reserve("c").isEmpty());
  }

  /**
   * Verifies hash routing, competing workers, retry routing and a changed thread count.
   *
   * @throws Exception if hashing or concurrent claiming fails
   */
  @Test
  void hashPartitionsAreStableAndClaimsRemainDisjoint() throws Exception {
    int partitions = 4;
    Map<Long, Long> hashes = new HashMap<>();
    for (int job = 0; job < 24; job++) {
      Long id = transcriptionDao.create("hash-routing", List.of("a", "b"));
      byte[] digest =
          java.security.MessageDigest.getInstance("MD5")
              .digest(id.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
      long hash = Long.parseLong(HexFormat.of().formatHex(digest).substring(0, 8), 16);
      hashes.put(id, hash);
    }
    var claims = new ArrayList<TranscriptionDao.Chunk>();
    try (var pool = Executors.newFixedThreadPool(8)) {
      var pending = new ArrayList<Future<List<TranscriptionDao.Chunk>>>();
      // Two simulated worker processes each have four admission threads.
      for (int thread = 0; thread < 8; thread++) {
        int partition = thread % partitions;
        pending.add(
            pool.submit(
                () -> {
                  var owned = new ArrayList<TranscriptionDao.Chunk>();
                  while (true) {
                    var batch = transcriptionDao.claimForDispatcher(1, partition, partitions);
                    if (batch.isEmpty()) {
                      return owned;
                    }
                    var chunk = batch.getFirst();
                    assertEquals(partition, hashes.get(chunk.job()) % partitions);
                    owned.add(chunk);
                  }
                }));
      }
      for (var future : pending) {
        claims.addAll(future.get());
      }
    }
    assertEquals(48, claims.size());
    assertEquals(
        48, claims.stream().map(chunk -> chunk.job() + ":" + chunk.index()).distinct().count());
    var retry = claims.getFirst();
    transcriptionDao.outcome(retry, null, "retry", true, 0, false);
    // Changing thread count changes routing, but processing claims must not be picked again.
    int newPartition = (int) (hashes.get(retry.job()) % 3);
    for (int partition = 0; partition < 3; partition++) {
      var batch = transcriptionDao.claimForDispatcher(1, partition, 3);
      if (partition == newPartition) {
        assertEquals(1, batch.size());
        assertEquals(retry.job(), batch.getFirst().job());
        assertEquals(retry.index(), batch.getFirst().index());
        assertEquals(2, batch.getFirst().attempt());
      } else {
        assertTrue(batch.isEmpty());
      }
    }
    assertThrows(
        IllegalArgumentException.class, () -> transcriptionDao.claimForDispatcher(1, 4, 4));
    assertThrows(
        org.springframework.boot.context.properties.bind.BindException.class,
        () -> settings(Map.of("ambience.dispatcher-threads", 0)));
  }

  /**
   * Verifies that V4 preserves existing UUID-era jobs, ordered chunks and foreign keys.
   *
   * @throws Exception if legacy fixture setup or migration fails
   */
  @Test
  void numericIdMigrationPreservesExistingData() throws Exception {
    var source = db.getDataSource();
    db.execute("DROP SCHEMA " + schema + " CASCADE");
    db.execute("CREATE SCHEMA " + schema);
    Flyway.configure().dataSource(source).schemas(schema).target("3").load().migrate();
    UUID oldId = UUID.randomUUID();
    db.update(
        "INSERT INTO jobs(id,user_id,status,transcript_text) VALUES (?,?,'completed','first\n"
            + "second')",
        oldId,
        "alex");
    db.update(
        "INSERT INTO job_chunks(job_id,chunk_index,audio_uri,status,attempt_count,transcript_text)"
            + " VALUES (?,0,'s3://demo/first.wav','completed',1,'first'),"
            + " (?,1,'s3://demo/second.wav','completed',1,'second')",
        oldId,
        oldId);
    Flyway.configure().dataSource(source).schemas(schema).load().migrate();
    Long migrated = db.queryForObject("SELECT id FROM jobs WHERE user_id='alex'", Long.class);
    assertTrue(migrated > 0);
    assertEquals(
        2,
        db.queryForObject(
            "SELECT count(*) FROM job_chunks WHERE job_id=?", Integer.class, migrated));
    assertEquals(
        List.of(0, 1),
        db.queryForList("SELECT chunk_index FROM job_chunks ORDER BY chunk_index", Integer.class));
    assertEquals("first\nsecond", transcriptionDao.get(migrated).get("transcriptText"));
    assertEquals(migrated.toString(), transcriptionDao.get(migrated).get("jobId"));
    assertTrue(transcriptionDao.create("sam", List.of("s3://demo/third.wav")) > migrated);
    assertThrows(
        org.springframework.dao.DataAccessException.class,
        () ->
            db.update(
                "INSERT INTO job_chunks(job_id,chunk_index,audio_uri) VALUES"
                    + " (9223372036854775807,0,'invalid')"));
  }

  /**
   * Verifies concurrent submissions receive unique database-generated IDs without client counters.
   *
   * @throws Exception if a submission task fails
   */
  @Test
  void concurrentSubmissionsReceiveUniqueNumericIds() throws Exception {
    var ids = new HashSet<Long>();
    try (var callers = Executors.newFixedThreadPool(4)) {
      var futures = new ArrayList<Future<Long>>();
      for (int i = 0; i < 20; i++) {
        futures.add(
            callers.submit(() -> transcriptionDao.create("alex", List.of("s3://demo/chunk.wav"))));
      }
      for (var future : futures) assertTrue(ids.add(future.get()));
    }
    assertEquals(20, ids.size());
    assertTrue(ids.stream().allMatch(id -> id > 0));
    assertTrue(
        transcriptionDao.create("sam", List.of("s3://demo/next.wav")) > Collections.max(ids));
  }

  /** A future retry is not claimable, and one permanent failure retains successful partial text. */
  @Test
  void delayedRetryAndPartialFailure() {
    Long id = transcriptionDao.create("alex", List.of("a", "b"));
    var chunks = transcriptionDao.claim(2);
    transcriptionDao.outcome(chunks.get(0), null, "temporary", true, 60000, false);
    transcriptionDao.outcome(chunks.get(1), "second", null, false, 0, false);
    assertTrue(transcriptionDao.claim(1).isEmpty());
    assertEquals("processing", transcriptionDao.get(id).get("jobStatus"));
    assertNull(transcriptionDao.get(id).get("transcriptText"));
    db.update("UPDATE job_chunks SET next_attempt_at=now()-interval '1 second' WHERE job_id=?", id);
    var retry = transcriptionDao.claim(1).getFirst();
    assertEquals(2, retry.attempt());
    transcriptionDao.outcome(retry, null, "ASR HTTP 404", false, 0, false);
    var result = transcriptionDao.get(id);
    assertEquals("failed", result.get("jobStatus"));
    assertEquals("second", result.get("transcriptText"));
    assertNotNull(result.get("completedTime"));
  }

  /** Duplicate completion cannot replace the transcript or completion timestamp. */
  @Test
  void duplicateOutcomeIsIdempotent() {
    Long id = transcriptionDao.create("alex", List.of("a"));
    var chunk = transcriptionDao.claim(1).getFirst();
    transcriptionDao.outcome(chunk, "original", null, false, 0, false);
    var before = transcriptionDao.get(id);
    transcriptionDao.outcome(chunk, null, "late failure", false, 0, false);
    transcriptionDao.outcome(chunk, "duplicate", null, false, 0, false);
    assertEquals(before, transcriptionDao.get(id));
  }

  /** A restarted DAO recovers expired work without freeing uncertain remote capacity. */
  @Test
  void recoveryPreservesSlotsAndIgnoresFreshAttempts() throws Exception {
    Long expired = transcriptionDao.create("alex", List.of("a"));
    transcriptionDao.claim(1);
    expire(expired);
    Long fresh = transcriptionDao.create("sam", List.of("b"));
    transcriptionDao.claim(1);
    var capacity = new AsrCapacityDao(db, transcriptionDao.tx());
    capacity.configure(100);
    capacity.reserve("terminated-worker");
    var restarted = new TranscriptionDao(db, transcriptionDao.tx(), settings(Map.of()));
    restarted.sweep();
    assertEquals(
        "retry_wait",
        db.queryForObject("SELECT status FROM job_chunks WHERE job_id=?", String.class, expired));
    assertEquals(
        "processing",
        db.queryForObject("SELECT status FROM job_chunks WHERE job_id=?", String.class, fresh));
    assertEquals(1, capacity.occupied());
    assertEquals(expired, restarted.claim(1).getFirst().job());
  }

  /** Concurrent mixed results finalize exactly one failed parent with ordered successful text. */
  @Test
  void concurrentSuccessAndFailureFinalizePartialTranscript() throws Exception {
    Long id = transcriptionDao.create("alex", List.of("a", "b"));
    var chunks = transcriptionDao.claim(2);
    var gate = new CountDownLatch(1);
    try (var executor = Executors.newFixedThreadPool(2)) {
      var success =
          executor.submit(
              () -> {
                gate.await();
                transcriptionDao.outcome(chunks.get(0), "first", null, false, 0, false);
                return null;
              });
      var failure =
          executor.submit(
              () -> {
                gate.await();
                transcriptionDao.outcome(chunks.get(1), null, "missing", false, 0, false);
                return null;
              });
      gate.countDown();
      success.get(10, TimeUnit.SECONDS);
      failure.get(10, TimeUnit.SECONDS);
    }
    assertEquals("failed", transcriptionDao.get(id).get("jobStatus"));
    assertEquals("first", transcriptionDao.get(id).get("transcriptText"));
    assertNotNull(transcriptionDao.get(id).get("completedTime"));
  }

  /** Expiry is idempotent; a late release cannot clear a replacement token. */
  @Test
  void expiredReservationsAreReclaimedWithoutProcessRegistry() {
    var capacity = new AsrCapacityDao(db, transcriptionDao.tx());
    capacity.configure(2);
    int expired = capacity.reserve("old-token").orElseThrow();
    int fresh = capacity.reserve("fresh-token").orElseThrow();
    db.update(
        "UPDATE asr_slots SET reserved_at=clock_timestamp()-interval '31 seconds' WHERE slot_id=?",
        expired);
    assertFalse(capacity.isCurrent(expired, "old-token", 30000));
    assertTrue(capacity.isCurrent(fresh, "fresh-token", 30000));
    assertEquals(1, capacity.reclaimExpired(30000));
    assertEquals(0, capacity.reclaimExpired(30000));
    assertEquals(expired, capacity.reserve("replacement-token").orElseThrow());
    capacity.release(expired, "old-token");
    assertEquals(2, capacity.occupied());
    assertTrue(capacity.isCurrent(expired, "replacement-token", 30000));
    assertNull(db.queryForObject("SELECT to_regclass('worker_processes')::text", String.class));
  }

  /**
   * Moves processing timestamps into the past so timeout recovery can be tested without sleeping.
   *
   * @param id test job whose chunks should appear older than the 30-second processing timeout
   */
  void expire(Long id) {
    db.update(
        "UPDATE job_chunks SET processing_started_at=now()-interval '31 seconds' WHERE job_id=?",
        id);
  }
}
