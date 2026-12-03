package local.ambience;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Immutable application settings shared through constructor injection.
 *
 * @param globalQuota shared ASR concurrency ceiling across all workers
 * @param dispatcherThreads number of job-hash partitions and admission threads per worker
 * @param localQuota maximum admitted attempts in this process
 * @param asrUrl ASR service base URL
 * @param connectTimeoutMs HTTP connection timeout
 * @param responseTimeoutMs HTTP response timeout
 * @param maxAttempts maximum claims per chunk including the first attempt
 * @param processingTimeoutMs age at which an unfinished attempt can be recovered
 * @param recoveryIntervalMs delay between recovery sweeps
 * @param recoveryBatchSize maximum expired attempts examined per sweep
 * @param pollMinMs initial idle polling delay
 * @param pollMaxMs maximum idle polling and dispatcher error delay
 * @param retryBaseMs initial exponential retry delay
 * @param retryMaxMs maximum exponential retry delay before jitter
 * @param retryJitterMs exclusive upper bound of retry jitter; zero disables jitter
 * @param ioRetryMs retry delay after transport or persistence failure
 * @param throttlePauseMs admission pause after HTTP 429
 * @param shutdownGraceMs maximum task drain time during shutdown
 * @param maxUserIdLength maximum user identifier length
 * @param maxChunksPerJob maximum submitted audio chunks per job
 * @param maxAudioPathLength maximum audio URI length
 * @param defaultPageSize default history page size
 * @param slotTimeoutMs safe reservation lifetime under the bounded ASR execution assumption
 * @param maxPageSize maximum history page size
 */
@ConfigurationProperties(prefix = "ambience")
public record ApplicationSettings(
    int globalQuota,
    int dispatcherThreads,
    int localQuota,
    String asrUrl,
    long connectTimeoutMs,
    long responseTimeoutMs,
    int maxAttempts,
    long processingTimeoutMs,
    long recoveryIntervalMs,
    int recoveryBatchSize,
    long pollMinMs,
    long pollMaxMs,
    long retryBaseMs,
    long retryMaxMs,
    long retryJitterMs,
    long ioRetryMs,
    long throttlePauseMs,
    long shutdownGraceMs,
    int maxUserIdLength,
    int maxChunksPerJob,
    int maxAudioPathLength,
    int defaultPageSize,
    int maxPageSize,
    long slotTimeoutMs) {
  /**
   * Rejects invalid settings before starting services.
   *
   * @throws IllegalArgumentException if a bound or dependent setting is inconsistent
   */
  public ApplicationSettings {
    if (slotTimeoutMs <= 0
        || dispatcherThreads <= 0
        || globalQuota <= 0
        || localQuota <= 0
        || connectTimeoutMs <= 0
        || responseTimeoutMs <= 0
        || maxAttempts <= 0
        || processingTimeoutMs <= 0
        || recoveryIntervalMs <= 0
        || recoveryBatchSize <= 0
        || pollMinMs <= 0
        || pollMaxMs <= 0
        || retryBaseMs <= 0
        || retryMaxMs <= 0
        || ioRetryMs <= 0
        || throttlePauseMs <= 0
        || shutdownGraceMs <= 0
        || maxUserIdLength <= 0
        || maxChunksPerJob <= 0
        || maxAudioPathLength <= 0
        || defaultPageSize <= 0
        || maxPageSize <= 0) {
      throw new IllegalArgumentException(
          "Capacity, retry, polling and API limits must be positive");
    }
    if (localQuota > globalQuota
        || retryJitterMs < 0
        || pollMinMs > pollMaxMs
        || retryBaseMs > retryMaxMs
        || defaultPageSize > maxPageSize
        || responseTimeoutMs >= processingTimeoutMs
        || slotTimeoutMs <= responseTimeoutMs) {
      throw new IllegalArgumentException(
          "Inconsistent application settings; check ambience.properties");
    }
    if (asrUrl == null || !(asrUrl.startsWith("http://") || asrUrl.startsWith("https://"))) {
      throw new IllegalArgumentException("ASR URL must use HTTP or HTTPS");
    }
  }
}
