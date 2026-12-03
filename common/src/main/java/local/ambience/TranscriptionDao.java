package local.ambience;

import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.support.TransactionTemplate;

@Repository
public class TranscriptionDao {
  private final JdbcTemplate db;
  private final TransactionTemplate tx;
  private final ApplicationSettings settings;

  /**
   * Returns the JDBC facade used by this DAO and its collaborating components.
   *
   * @return the shared JDBC template backed by the configured data source
   */
  public JdbcTemplate db() {
    return db;
  }

  /**
   * Returns the transaction template for short, atomic database operations.
   *
   * @return the transaction template associated with this DAO's data source
   */
  public TransactionTemplate tx() {
    return tx;
  }

  /**
   * Creates the data access component for transcription jobs and ordered chunks.
   *
   * @param db JDBC template used to execute queries and state transitions
   * @param tx transaction template using the same data source as {@code db}
   * @param settings retry and recovery policy shared by API and Worker
   */
  public TranscriptionDao(JdbcTemplate db, TransactionTemplate tx, ApplicationSettings settings) {
    this.db = db;
    this.tx = tx;
    this.settings = settings;
  }

  /**
   * Persists a job and all input chunks atomically, preserving their input order.
   *
   * <p>Chunks are immediately eligible for claiming after commit. The caller must validate the user
   * identifier and paths before invoking this method; a database failure rolls back all inserts.
   *
   * @param user nonblank user identifier associated with the job
   * @param paths nonempty, ordered list of nonblank audio URIs; duplicates retain separate
   *     positions
   * @return the database-generated numeric ID of the committed job
   * @throws org.springframework.dao.DataAccessException if any database write fails
   */
  public Long create(String user, List<String> paths) {
    return tx.execute(
        s -> {
          Long id =
              db.queryForObject(
                  "INSERT INTO jobs(user_id) VALUES (?) RETURNING id", Long.class, user);
          for (int i = 0; i < paths.size(); i++)
            db.update(
                "INSERT INTO job_chunks(job_id,chunk_index,audio_uri) VALUES (?,?,?)",
                id,
                i,
                paths.get(i));
          return id;
        });
  }

  /**
   * Identifies one claimed chunk and the attempt generation authorized to update it.
   *
   * @param job parent job identifier
   * @param index zero-based input position within the job
   * @param uri audio location passed to the ASR provider
   * @param attempt one-based claim generation, used to reject stale results
   */
  public record Chunk(Long job, int index, String uri, int attempt) {}

  /**
   * Atomically claims up to the reserved capacity from the due-work queue.
   *
   * <p>Eligible rows are selected by retry deadline, job ID and chunk index using {@code FOR UPDATE
   * SKIP LOCKED}. Each claimed row becomes processing and increments its attempt counter before
   * commit. The returned list itself has no guaranteed order.
   *
   * @param n nonnegative maximum number of chunks; the caller must reserve capacity first
   * @return claimed chunks, possibly empty or fewer than {@code n}
   * @throws org.springframework.dao.DataAccessException if the claim transaction fails
   */
  public List<Chunk> claim(int n) {
    return claimForDispatcher(n, 0, 1);
  }

  /**
   * Claims due chunks belonging to one deterministic job-hash partition.
   *
   * <p>Routing is unsigned32(MD5(jobId text)) modulo dispatcherCount. All chunks of a job share a
   * partition, but their ASR calls can execute concurrently. Database row locks still prevent
   * duplicate claims when multiple worker processes poll the same partition.
   *
   * @param n maximum chunks to claim; production dispatchers pass one
   * @param dispatcherIndex zero-based admission thread index
   * @param dispatcherCount positive number of admission threads in the calling worker
   * @return committed claims in this partition, possibly empty
   * @throws IllegalArgumentException if the limit or partition arguments are invalid
   */
  public List<Chunk> claimForDispatcher(int n, int dispatcherIndex, int dispatcherCount) {
    if (n < 0 || dispatcherCount < 1 || dispatcherIndex < 0 || dispatcherIndex >= dispatcherCount) {
      throw new IllegalArgumentException("Invalid claim limit or dispatcher partition");
    }
    // Claim only this scheduler partition; do not claim and then return another partition.
    // Workers may share partitions; row locks and processing state prevent duplicate claims.
    return tx.execute(
        s ->
            db.query(
                """
WITH picked AS (SELECT job_id,chunk_index FROM job_chunks WHERE status IN ('pending','retry_wait') AND next_attempt_at<=now()
AND mod(dispatch_hash, ?) = ?
ORDER BY next_attempt_at,job_id,chunk_index LIMIT ? FOR UPDATE SKIP LOCKED)
UPDATE job_chunks c SET status='processing',processing_started_at=now(),first_processing_started_at=COALESCE(c.first_processing_started_at,now()),attempt_count=c.attempt_count+1 FROM picked p
WHERE c.job_id=p.job_id AND c.chunk_index=p.chunk_index RETURNING c.*
""",
                (r, i) ->
                    new Chunk(
                        r.getObject("job_id", Long.class),
                        r.getInt("chunk_index"),
                        r.getString("audio_uri"),
                        r.getInt("attempt_count")),
                dispatcherCount,
                dispatcherIndex,
                n));
  }

  /**
   * Records an outcome for the current processing generation and finalizes its parent if ready.
   *
   * <p>Locks the parent job before updating its chunk. A state or generation mismatch is a no-op. A
   * non-null transcript marks success; failures retry only when requested and the configured
   * attempt budget has not been exhausted. Once every chunk is terminal, successful text is joined
   * in input order, and any failed chunk makes the parent failed. This method does not release ASR
   * capacity.
   *
   * @param c claimed chunk identity and expected attempt generation
   * @param text successful transcript, including an empty string; {@code null} indicates failure
   * @param error diagnostic for a failed attempt, or {@code null} for success
   * @param retry whether a failed attempt may be retried within the configured attempt budget
   * @param delay nonnegative delay in milliseconds before a retry becomes eligible
   * @param expired whether to additionally require the configured processing timeout
   * @throws org.springframework.dao.DataAccessException if persistence or finalization fails
   */
  public void outcome(
      Chunk c, String text, String error, boolean retry, long delay, boolean expired) {
    tx.executeWithoutResult(
        s -> {
          db.queryForObject("SELECT id FROM jobs WHERE id=? FOR UPDATE", Long.class, c.job());
          int count =
              db.update(
                  "UPDATE job_chunks SET"
                      + " status=?,transcript_text=?,error=?,next_attempt_at=now()+(? * interval '1"
                      + " millisecond') WHERE job_id=? AND chunk_index=? AND status='processing'"
                      + " AND attempt_count=? AND (NOT ? OR processing_started_at<=now()-(? *"
                      + " interval '1 millisecond'))",
                  text != null
                      ? "completed"
                      : retry && c.attempt() < settings.maxAttempts() ? "retry_wait" : "failed",
                  text,
                  error,
                  delay,
                  c.job(),
                  c.index(),
                  c.attempt(),
                  expired,
                  settings.processingTimeoutMs());
          if (count == 0) return;
          db.update("UPDATE jobs SET status='processing' WHERE id=? AND status='pending'", c.job());
          Integer pending =
              db.queryForObject(
                  "SELECT count(*) FROM job_chunks WHERE job_id=? AND status NOT IN"
                      + " ('completed','failed')",
                  Integer.class,
                  c.job());
          if (pending == 0)
            db.update(
                "UPDATE jobs SET status=CASE WHEN EXISTS(SELECT 1 FROM job_chunks WHERE job_id=?"
                    + " AND status='failed') THEN 'failed' ELSE 'completed'"
                    + " END,transcript_text=(SELECT string_agg(transcript_text,E'\\n"
                    + "' ORDER BY chunk_index) FROM job_chunks WHERE job_id=? AND"
                    + " status='completed'),completed_time=now() WHERE id=?",
                c.job(),
                c.job(),
                c.job());
        });
  }

  /**
   * Recovers expired processing attempts using the configured timeout and sweep batch size.
   *
   * <p>Rechecks each candidate under the outcome transaction, requeues it if attempts remain, or
   * fails it and finalizes the parent when appropriate. This timeout does not prove that the remote
   * ASR call ended and therefore does not release or reclaim provider slots.
   *
   * @throws org.springframework.dao.DataAccessException if scanning or recovery fails
   */
  public void sweep() {
    for (Chunk c :
        db.query(
            "SELECT * FROM job_chunks WHERE status='processing' AND"
                + " processing_started_at<=now()-(? * interval '1 millisecond') ORDER BY"
                + " processing_started_at LIMIT ?",
            (r, i) ->
                new Chunk(
                    r.getObject("job_id", Long.class),
                    r.getInt("chunk_index"),
                    r.getString("audio_uri"),
                    r.getInt("attempt_count")),
            settings.processingTimeoutMs(),
            settings.recoveryBatchSize())) outcome(c, null, "processing timeout", true, 0, true);
  }

  /**
   * Reads job details and ordered chunk statuses from one repeatable-read snapshot.
   *
   * <p>The response exposes a pending job as processing if a chunk has already left pending.
   * Transcript and completion time remain null until finalization; a failed job can contain partial
   * successful text.
   *
   * @param id numeric job ID to look up
   * @return job metadata and {@code chunkStatuses}, or {@code null} if the job does not exist
   * @throws org.springframework.dao.DataAccessException if the snapshot query fails
   */
  public Map<String, Object> get(Long id) {
    return tx.execute(
        s -> {
          // One snapshot for status and chunks, including concurrent finalization.
          db.execute("SET TRANSACTION ISOLATION LEVEL REPEATABLE READ");
          var rows =
              db.queryForList(
                  "SELECT id AS \"jobId\",user_id AS \"userId\",status AS"
                      + " \"jobStatus\",transcript_text AS \"transcriptText\",completed_time AS"
                      + " \"completedTime\",created_at AS \"createdAt\" FROM jobs WHERE id=?",
                  id);
          if (rows.isEmpty()) return null;
          var row = rows.getFirst();
          // Decimal strings preserve the full BIGINT range in JavaScript clients.
          row.put("jobId", row.get("jobId").toString());
          var chunks =
              db.queryForList(
                  "SELECT audio_uri AS \"audioPath\",chunk_index AS"
                      + " \"chunkIndex\",status,attempt_count AS"
                      + " \"attemptCount\",first_processing_started_at AS"
                      + " \"firstProcessingStartedAt\",error FROM job_chunks WHERE job_id=? ORDER"
                      + " BY chunk_index",
                  id);
          var statuses = new LinkedHashMap<String, Object>();
          for (var chunk : chunks)
            statuses.put((String) chunk.get("audioPath"), chunk.get("status"));
          row.put("chunkStatuses", statuses);
          row.put("chunks", chunks);
          if (row.get("jobStatus").equals("pending")
              && chunks.stream().anyMatch(c -> !c.get("status").equals("pending")))
            row.put("jobStatus", "processing");
          return row;
        });
  }
}
