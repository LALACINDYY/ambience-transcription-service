package local.ambience;

import jakarta.annotation.PreDestroy;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/**
 * Coordinates durable claims, capacity admission and attempt completion.
 *
 * <p>Reading order: start() -> loop() -> dispatchOne() -> process() -> releaseSlot(). One
 * scheduling thread admits work by default; virtual threads execute ASR calls concurrently.
 */
@Component
public class Dispatcher {
  private static final Logger log = LoggerFactory.getLogger(Dispatcher.class);
  private final TranscriptionDao transcriptionDao;
  private final int quota;
  private final ApplicationSettings settings;
  private final AsrCapacityDao capacityDao;
  private final AsrClient client;
  // Local admission limit: permits belong to this JVM, not to all Worker instances.
  private final Semaphore permits;
  // Executes admitted ASR attempts concurrently; unclaimed work stays in PostgreSQL.
  private final ExecutorService tasks;
  // Runs recovery sweeps for expired chunk attempts.
  private final ScheduledExecutorService timers;
  // Process identity for slot ownership. This UUID is unrelated to numeric job IDs.
  private final String owner = UUID.randomUUID().toString();
  private volatile boolean running = true;
  private final List<Thread> dispatchers = new ArrayList<>();

  // Execution threads update this diagnostic counter concurrently.
  private final AtomicInteger active = new AtomicInteger();

  /**
   * Reports local admission counters and durable slot occupancy across all workers.
   *
   * <p>Counters and the database query are sampled separately, so this is observational data, not
   * an atomic accounting snapshot. Global occupancy includes slots retained by crashed workers.
   *
   * @return local quota, available permits, active attempts, global occupied slots and the current
   *     process identity
   * @throws org.springframework.dao.DataAccessException if global occupancy cannot be queried
   */
  public Map<String, Object> capacity() {
    // Read local counters and shared database capacity for the diagnostic endpoint.
    // These reads are separate observations, not one atomic snapshot.
    return Map.of(
        "dispatcherThreads",
        settings.dispatcherThreads(),
        "localQuota",
        quota,
        "localAvailable",
        permits.availablePermits(),
        "active",
        active.get(),
        "globalOccupied",
        capacityDao.occupied(),
        "globalQuota",
        capacityDao.limit(),
        "workerIdentity",
        owner);
  }

  // After HTTP 429, this Worker pauses new admissions until this epoch-millisecond timestamp.
  private final AtomicLong throttleUntil = new AtomicLong();

  /**
   * Receives worker dependencies; infrastructure is created by {@link WorkerConfiguration}.
   *
   * @param transcriptionDao persistence operations for claims and results
   * @param properties validated capacity and retry settings
   * @param capacityDao shared durable ASR capacity repository
   * @param client ASR transport with hidden retries disabled
   * @param tasks executor for concurrent ASR attempts
   * @param timers scheduler for expired-attempt recovery
   */
  public Dispatcher(
      TranscriptionDao transcriptionDao,
      ApplicationSettings properties,
      AsrCapacityDao capacityDao,
      AsrClient client,
      ExecutorService tasks,
      ScheduledExecutorService timers) {
    this.transcriptionDao = transcriptionDao;
    this.quota = properties.localQuota();
    this.settings = properties;
    this.capacityDao = capacityDao;
    this.client = client;
    this.tasks = tasks;
    this.timers = timers;
    // Initially, this process can admit up to localQuota attempts. Each admitted attempt uses one.
    this.permits = new Semaphore(quota);
  }

  /**
   * Starts job-hash admission threads and schedules a recovery sweep once the application is ready.
   *
   * <p>Called once by the Spring lifecycle. Recovery runs with the configured fixed delay; scan
   * failures are logged without cancelling later scheduled sweeps.
   */
  @EventListener(ApplicationReadyEvent.class)
  public void start() {
    // Startup 1: initialize/check the shared ASR limit before any requests are admitted.
    capacityDao.configure(settings.globalQuota());
    // Startup 2: the periodic sweep reclaims expired reservations and recovers timed-out chunks.
    timers.scheduleWithFixedDelay(
        () -> {
          try {
            capacityDao.reclaimExpired(settings.slotTimeoutMs());
            transcriptionDao.sweep();
          } catch (Exception e) {
            log.error("Recovery sweep failed", e);
          }
        },
        settings.recoveryIntervalMs(),
        settings.recoveryIntervalMs(),
        TimeUnit.MILLISECONDS);
    // Startup 3: start admission loops. The default is one thread, covering every ready job.
    for (int index = 0; index < settings.dispatcherThreads(); index++) {
      int dispatcherIndex = index;
      dispatchers.add(
          Thread.ofPlatform().name("dispatcher-" + index).start(() -> loop(dispatcherIndex)));
    }
  }

  /**
   * Releases a slot owned by this process and returns one local permit.
   *
   * <p>If the database update fails, the durable slot remains unavailable and an error is logged;
   * the local permit is still returned. Call exactly once per reservation, and only after the
   * request has completed or its transport has been cancelled under the provider assumption.
   *
   * @param reservationOwner per-attempt ownership token, fencing stale release retries
   * @param slot durable slot ID associated with the local permit being released
   */
  private void releaseSlot(int slot, String reservationOwner) {
    try {
      // Release 1: clear the durable reservation only if this process still owns it.
      capacityDao.release(slot, reservationOwner);
    } catch (Exception e) {
      log.error("Slot {} retained; expiry sweep will reclaim it", slot, e);
    } finally {
      // Release 2: return the local permit even if the DB release failed. The retained DB slot
      // still prevents global over-admission; the expiry sweep will reclaim it.
      permits.release();
    }
  }

  /**
   * Dispatches one chunk at a time while execution proceeds concurrently on virtual threads.
   *
   * <p>Idle polling backs off within configured bounds. Admission pauses after throttling.
   * Interrupting this thread ends admission; submitted tasks retain their own reservations.
   *
   * @param dispatcherIndex hash partition handled by this admission thread
   */
  private void loop(int dispatcherIndex) {
    long delay = settings.pollMinMs();
    while (running) {
      try {
        // Loop 1: honor any local pause requested by a previous HTTP 429 response.
        long pause = throttleUntil.get() - System.currentTimeMillis();
        if (pause > 0) {
          Thread.sleep(pause);
        }
        // Loop 2: arrange one attempt, then immediately try again; do not wait for ASR here.
        if (dispatchOne(dispatcherIndex)) {
          // Work was found: reset the idle delay for the next empty poll.
          delay = settings.pollMinMs();
        } else {
          // Loop 3: no capacity or no ready task; back off instead of continuously polling.
          Thread.sleep(delay);
          delay = delay >= settings.pollMaxMs() / 2 ? settings.pollMaxMs() : delay * 2;
        }
      } catch (InterruptedException interrupted) {
        // Shutdown interrupts admission waits; preserve the interrupt and exit this loop.
        Thread.currentThread().interrupt();
        break;
      } catch (Exception failure) {
        // A failed dispatch must not terminate the loop. Already-claimed work can recover later.
        log.error("Dispatcher failed; claims recover via sweep", failure);
        try {
          Thread.sleep(settings.pollMaxMs());
        } catch (InterruptedException interrupted) {
          Thread.currentThread().interrupt();
          break;
        }
      }
    }
  }

  /**
   * Acquires one local permit and one shared slot, then submits one committed claim.
   *
   * @param dispatcherIndex hash partition handled by this admission thread
   * @return true if an attempt was handed to the executor; false if capacity or work was absent
   * @throws InterruptedException if shutdown interrupts local capacity acquisition
   */
  private boolean dispatchOne(int dispatcherIndex) throws InterruptedException {
    // Admission 1: wait for a local permit BEFORE claiming a task or opening a DB transaction.
    permits.acquire();
    Integer slot = null;
    // A new token fences delayed release retries from a later reuse of this slot.
    String reservationOwner = owner + ":" + UUID.randomUUID();
    // Track who must return capacity: this method until submission, then process().
    boolean submitted = false;
    try {
      // Admission 2: reserve one database slot shared by every Worker process.
      slot = capacityDao.reserve(reservationOwner).orElse(null);
      if (slot == null) {
        // Global capacity is full. The finally block returns the unused local permit.
        return false;
      }
      // Admission 3: claim ONE due chunk and commit its processing state/attempt number.
      // With one dispatcher, every job is in partition zero. Multiple Workers use row locks
      // to claim different chunks even when they query the same partition.
      var chunks =
          transcriptionDao.claimForDispatcher(1, dispatcherIndex, settings.dispatcherThreads());
      if (chunks.isEmpty()) {
        // No ready chunk: finally returns both the reserved slot and the local permit.
        return false;
      }
      var chunk = chunks.getFirst();
      // Admission 4: expose progress on the parent job. This is a short database update.
      transcriptionDao
          .db()
          .update(
              "UPDATE jobs SET status='processing' WHERE id=? AND status='pending'", chunk.job());
      // Admission 5: hand execution to a virtual thread. This scheduling thread can then
      // admit another chunk while the submitted task waits for its ASR response.
      int reservedSlot = slot;
      tasks.submit(() -> process(chunk, reservedSlot, reservationOwner));
      submitted = true;
      return true;
    } finally {
      // Admission 6: if no execution task took ownership, return any acquired capacity here.
      // A claimed chunk left behind by a submission failure is recovered by the sweep.
      if (!submitted) {
        if (slot == null) {
          permits.release();
        } else {
          releaseSlot(slot, reservationOwner);
        }
      }
    }
  }

  /**
   * Computes capped exponential backoff without overflowing for large retry budgets.
   *
   * @param attempt one-based claim generation
   * @return retry delay in milliseconds, including configured random jitter
   */
  private long retryDelay(int attempt) {
    // Retry 1: double the base delay for each prior attempt, capped before adding jitter.
    long delay = settings.retryBaseMs();
    for (int retry = 1; retry < attempt && delay < settings.retryMaxMs(); retry++) {
      delay = delay >= settings.retryMaxMs() / 2 ? settings.retryMaxMs() : delay * 2;
    }
    // Retry 2: add a small random delay so retries do not all become eligible together.
    long jitter =
        settings.retryJitterMs() == 0
            ? 0
            : ThreadLocalRandom.current().nextLong(settings.retryJitterMs());
    // Retry 3: avoid overflowing a long when adding the configured jitter.
    return delay > Long.MAX_VALUE - jitter ? Long.MAX_VALUE : delay + jitter;
  }

  /**
   * Calls ASR once for a claimed generation, persists its outcome and accounts for capacity.
   *
   * <p>Successful responses provide UTF-8 text. HTTP 429 and 5xx are retryable within the DAO's
   * claim budget; other non-success statuses are terminal. A 429 also pauses local admission. I/O
   * failures request a retry after AsrClient cancels the failed HTTP request. Assumption:
   * cancellation terminates server-side ASR processing before capacity is reused. Persistence
   * failures are logged and may require the sweeper to recover the attempt.
   *
   * @param chunk committed claim containing the audio URI and the generation allowed to write
   *     results
   * @param reservationOwner per-attempt ownership token
   * @param slot durable slot reserved for this attempt, with one local permit held
   */
  private void process(TranscriptionDao.Chunk chunk, int slot, String reservationOwner) {
    // Execution 1: count this attempt as active.
    active.incrementAndGet();
    try {
      // A task that sat in the executor past expiry must not send with a reclaimed token.
      if (!capacityDao.isCurrent(slot, reservationOwner, settings.slotTimeoutMs())) return;
      // Execution 2: send one ASR request. No JDBC connection or transaction is held here.
      AsrClient.Response response = client.transcribe(chunk.uri());
      // transcribe() returned a fully consumed HTTP response, including non-2xx responses.
      int code = response.statusCode();
      long delay = retryDelay(chunk.attempt());
      // Execution 3: a 429 pauses new admissions in this process and delays this retry.
      if (code == 429) {
        throttleUntil.accumulateAndGet(
            System.currentTimeMillis() + settings.throttlePauseMs(), Math::max);
        log.error("ASR_THROTTLED: 429; pausing new admission");
        delay = Math.max(delay, settings.throttlePauseMs());
      }
      // Execution 4: persist the response in a short transaction. The DAO locks the parent,
      // updates this chunk only if its attempt is current, then checks whether all chunks ended.
      // 2xx saves text; 429/5xx can retry within the attempt budget; other errors are terminal.
      transcriptionDao.outcome(
          chunk,
          code >= 200 && code < 300 ? response.body() : null,
          code >= 200 && code < 300 ? null : "ASR HTTP " + code,
          code == 429 || code >= 500,
          delay,
          false);
    } catch (Exception e) {
      // Execution 5: transport or persistence failed. Ask the DAO to schedule a bounded retry.
      log.error("ASR attempt failed job={} chunk={}", chunk.job(), chunk.index(), e);
      try {
        transcriptionDao.outcome(
            chunk, null, "I/O or persistence failure", true, settings.ioRetryMs(), false);
      } catch (Exception ignored) {
        // If even this write fails, leave the durable processing row for the recovery sweep.
        log.error("Result persistence failed; sweeper will recover");
      }
    } finally {
      // Execution 6: the response completed or AsrClient cancelled the failed request.
      // ASSUMPTION: cancelling the HTTP request also stops remote ASR processing.
      // This is a provider contract for this exercise, not a generic HTTP guarantee.
      active.decrementAndGet();
      releaseSlot(slot, reservationOwner);
    }
  }

  /**
   * Stops admission and gives submitted tasks the configured grace period to finish during
   * shutdown.
   *
   * <p>Interrupts the dispatcher, shuts down the task executor and cancels pending timer work.
   * Interruption preserves the caller's interrupt flag. Unreleased durable slots remain occupied;
   * abrupt process death is handled by the next surviving/restarted Worker expiry sweep.
   */
  @PreDestroy
  public void stop() {
    // Shutdown 1: stop scheduling new work and interrupt threads waiting for admission.
    running = false;
    for (Thread dispatcher : dispatchers) {
      dispatcher.interrupt();
    }
    // Wait for in-progress admission to finish its handoff or release before stopping execution.
    for (Thread dispatcher : dispatchers) {
      try {
        dispatcher.join(settings.shutdownGraceMs());
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        break;
      }
    }
    // Shutdown 2: reject new submissions and give already-submitted ASR attempts time to finish.
    tasks.shutdown();
    try {
      tasks.awaitTermination(settings.shutdownGraceMs(), TimeUnit.MILLISECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
    // Shutdown 3: cancel recovery timers. Unreleased DB slots remain reserved.
    timers.shutdownNow();
  }
}
