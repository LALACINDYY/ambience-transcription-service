package local.ambience;

import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.support.TransactionTemplate;

/** Coordinates durable ASR permits using one capacity setting shared by all workers. */
@Repository
public class AsrCapacityDao {
  private final JdbcTemplate db;
  private final TransactionTemplate transactions;

  /**
   * Creates the global capacity repository.
   *
   * @param db database connection facade
   * @param transactions transaction template for the same database
   */
  public AsrCapacityDao(JdbcTemplate db, TransactionTemplate transactions) {
    this.db = db;
    this.transactions = transactions;
  }

  /**
   * Initializes or changes the shared limit without discarding occupied slots.
   *
   * <p>A changed limit requires draining all existing reservations first. Every reservation locks
   * the same configuration row, so changing the limit cannot race a new reservation.
   *
   * @param requestedLimit positive vendor-approved concurrency limit
   * @throws IllegalStateException if a different limit is requested while slots remain occupied
   */
  public void configure(int requestedLimit) {
    transactions.executeWithoutResult(
        status -> {
          db.update(
              "INSERT INTO asr_capacity(id,max_concurrency) VALUES (1,?) ON CONFLICT DO NOTHING",
              requestedLimit);
          int current =
              db.queryForObject(
                  "SELECT max_concurrency FROM asr_capacity WHERE id=1 FOR UPDATE", Integer.class);
          if (current != requestedLimit && occupied() > 0) {
            throw new IllegalStateException(
                "Drain ASR reservations before changing global quota; deploy identical"
                    + " configuration to all workers");
          }
          // Add free slots without deleting occupied reservations or reclaiming uncertain calls.
          db.update(
              "INSERT INTO asr_slots(slot_id) SELECT generate_series(1,?) ON CONFLICT DO NOTHING",
              requestedLimit);
          db.update("UPDATE asr_capacity SET max_concurrency=? WHERE id=1", requestedLimit);
        });
  }

  /**
   * Reserves one shared slot before sending a remote request.
   *
   * @param owner unique token for this reservation
   * @return reserved slot ID, or empty if the shared budget is occupied
   */
  public Optional<Integer> reserve(String owner) {
    return transactions.execute(
        status -> {
          // The database limit is authoritative across every Worker process.
          int limit =
              db.queryForObject(
                  "SELECT max_concurrency FROM asr_capacity WHERE id=1 FOR UPDATE", Integer.class);
          var slots =
              db.query(
                  """
                  WITH selected AS (
                    SELECT slot_id FROM asr_slots
                    WHERE owner IS NULL AND slot_id <= ?
                    ORDER BY slot_id LIMIT 1 FOR UPDATE SKIP LOCKED
                  )
                  UPDATE asr_slots s SET owner=?,reserved_at=now()
                  FROM selected p WHERE s.slot_id=p.slot_id RETURNING s.slot_id
                  """,
                  (row, index) -> row.getInt(1),
                  limit,
                  owner);
          return slots.stream().findFirst();
        });
  }

  /**
   * Releases a reservation only if it still belongs to the caller.
   *
   * @param slot durable reservation ID
   * @param owner identity that originally acquired the reservation
   */
  public void release(int slot, String owner) {
    db.update(
        "UPDATE asr_slots SET owner=NULL,reserved_at=NULL WHERE slot_id=? AND owner=?",
        slot,
        owner);
  }

  /**
   * Reclaims expired reservations in one idempotent database statement. Assumes remote work cannot
   * outlive the configured reservation lifetime.
   *
   * @param timeoutMs safe reservation lifetime measured from reserved_at
   * @return number of reclaimed slots
   */
  public int reclaimExpired(long timeoutMs) {
    return db.update(
        "UPDATE asr_slots SET owner=NULL,reserved_at=NULL WHERE owner IS NOT NULL"
            + " AND reserved_at <= clock_timestamp()-(? * interval '1 millisecond')",
        timeoutMs);
  }

  /**
   * Rejects queued execution after its reservation expired or was replaced.
   *
   * @param slot reserved slot ID
   * @param token unique reservation owner
   * @param timeoutMs reservation lifetime
   * @return whether this token still owns an unexpired reservation
   */
  public boolean isCurrent(int slot, String token, long timeoutMs) {
    return Boolean.TRUE.equals(
        db.queryForObject(
            "SELECT EXISTS(SELECT 1 FROM asr_slots WHERE slot_id=? AND owner=?"
                + " AND reserved_at > clock_timestamp()-(? * interval '1 millisecond'))",
            Boolean.class,
            slot,
            token,
            timeoutMs));
  }

  /**
   * @return number of occupied slots, including reservations retained after crashes
   */
  public int occupied() {
    return db.queryForObject(
        "SELECT count(*) FROM asr_slots WHERE owner IS NOT NULL", Integer.class);
  }

  /**
   * @return authoritative concurrency limit shared by all workers
   */
  public int limit() {
    return db.queryForObject("SELECT max_concurrency FROM asr_capacity WHERE id=1", Integer.class);
  }
}
