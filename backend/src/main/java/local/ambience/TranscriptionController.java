package local.ambience;

import java.util.*;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
public class TranscriptionController {
  private final TranscriptionDao transcriptionDao;
  private final ApplicationSettings settings;

  /**
   * Creates the public HTTP API with its transcription data access component.
   *
   * @param s DAO used to submit jobs and retrieve results
   * @param settings centralized input and pagination limits
   */
  public TranscriptionController(TranscriptionDao s, ApplicationSettings settings) {
    transcriptionDao = s;
    this.settings = settings;
  }

  /**
   * Represents an ordered audio transcription request.
   *
   * @param userId user identifier stored with the job; not an authentication credential
   * @param audioChunkPaths audio URIs in the required transcript order
   */
  public record Submission(String userId, List<String> audioChunkPaths) {}

  /**
   * Validates a request and returns an accepted response only after the job commits.
   *
   * @param r request with nonblank user ID and audio paths within configured input limits
   * @return HTTP 202 with the numeric job ID and a Location header for polling
   * @throws ResponseStatusException with HTTP 400 if a field violates the input constraints
   */
  @PostMapping("/transcribe")
  public ResponseEntity<?> submit(@RequestBody Submission r) {
    if (r.userId() == null
        || r.userId().isBlank()
        || r.userId().length() > settings.maxUserIdLength()
        || r.audioChunkPaths() == null
        || r.audioChunkPaths().isEmpty()
        || r.audioChunkPaths().size() > settings.maxChunksPerJob()
        || new HashSet<>(r.audioChunkPaths()).size() != r.audioChunkPaths().size()
        || r.audioChunkPaths().stream()
            .anyMatch(x -> x == null || x.isBlank() || x.length() > settings.maxAudioPathLength()))
      throw new ResponseStatusException(
          HttpStatus.BAD_REQUEST, "Input exceeds configured limits or contains empty values");
    Long id = transcriptionDao.create(r.userId(), r.audioChunkPaths());
    return ResponseEntity.accepted()
        .header("Location", "/transcript/" + id)
        .body(Map.of("jobId", id.toString()));
  }

  /**
   * Returns the current job status, ordered chunk statuses and available transcript.
   *
   * @param id numeric identifier from the submission response
   * @return job details, including completion time and any finalized partial transcript
   * @throws ResponseStatusException with HTTP 404 if the job is unknown
   */
  @GetMapping("/transcript/{id}")
  public Map<String, Object> get(@PathVariable Long id) {
    var r = transcriptionDao.get(id);
    if (r == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Unknown job");
    return r;
  }

  /**
   * Searches retained job history with optional filters and offset pagination.
   *
   * <p>Results are ordered newest first, using the numeric job ID to break creation-time ties. Each
   * returned job is read in its own snapshot; the entire result page is not atomic.
   *
   * @param userId exact user filter, or {@code null} to include all users
   * @param jobStatus pending, processing, completed or failed; {@code null} includes all statuses
   * @param limit page size within the configured maximum, using the configured default when omitted
   * @param offset nonnegative number of matching jobs to skip, defaulting to zero
   * @return a list of matching job-detail maps, possibly empty
   * @throws ResponseStatusException with HTTP 400 for an invalid status, limit or offset
   */
  @GetMapping("/transcript/search")
  public Object search(
      @RequestParam(required = false) String userId,
      @RequestParam(required = false) String jobStatus,
      @RequestParam(defaultValue = "${ambience.default-page-size}") int limit,
      @RequestParam(defaultValue = "0") int offset) {
    if (limit < 1
        || limit > settings.maxPageSize()
        || offset < 0
        || jobStatus != null
            && !Set.of("pending", "processing", "completed", "failed").contains(jobStatus))
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid filter or pagination");
    String sql = "SELECT id FROM jobs WHERE 1=1";
    var args = new ArrayList<Object>();
    if (userId != null) {
      sql += " AND user_id=?";
      args.add(userId);
    }
    if (jobStatus != null) {
      sql += " AND status=?";
      args.add(jobStatus);
    }
    sql += " ORDER BY created_at DESC,id DESC LIMIT ? OFFSET ?";
    args.add(limit);
    args.add(offset);
    return transcriptionDao.db().queryForList(sql, Long.class, args.toArray()).stream()
        .map(transcriptionDao::get)
        .toList();
  }
}
