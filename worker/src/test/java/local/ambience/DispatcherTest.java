package local.ambience;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;

/** Deterministic admission and failure-policy tests; no threads, sleeps or database required. */
class DispatcherTest {
  TranscriptionDao dao;
  AsrCapacityDao capacity;
  AsrClient client;
  ExecutorService tasks;
  ScheduledExecutorService timers;
  ApplicationSettings settings;
  Dispatcher dispatcher;
  TranscriptionDao.Chunk chunk = new TranscriptionDao.Chunk(1L, 0, "s3://demo/a.wav", 1);

  /** Creates mocks and a one-permit dispatcher, making capacity leaks observable. */
  @BeforeEach
  void setup() {
    dao = mock(TranscriptionDao.class);
    capacity = mock(AsrCapacityDao.class);
    client = mock(AsrClient.class);
    tasks = mock(ExecutorService.class);
    timers = mock(ScheduledExecutorService.class);
    settings = mock(ApplicationSettings.class);
    when(settings.localQuota()).thenReturn(1);
    when(settings.dispatcherThreads()).thenReturn(1);
    when(settings.retryBaseMs()).thenReturn(500L);
    when(settings.retryMaxMs()).thenReturn(30000L);
    when(settings.throttlePauseMs()).thenReturn(2000L);
    when(settings.ioRetryMs()).thenReturn(1000L);
    when(dao.db()).thenReturn(mock(JdbcTemplate.class));
    when(capacity.isCurrent(anyInt(), anyString(), anyLong())).thenReturn(true);
    when(capacity.reserve(anyString())).thenReturn(Optional.of(7));
    when(dao.claimForDispatcher(1, 0, 1)).thenReturn(List.of(chunk));
    dispatcher = new Dispatcher(dao, settings, capacity, client, tasks, timers);
  }

  /**
   * Runs a single admission without starting the infinite scheduling loop.
   *
   * @return whether execution was submitted
   */
  boolean dispatch() {
    return ReflectionTestUtils.invokeMethod(dispatcher, "dispatchOne", 0);
  }

  /** Executes the captured task synchronously so tests control completion precisely. */
  void complete() {
    var task = org.mockito.ArgumentCaptor.forClass(Runnable.class);
    verify(tasks).submit(task.capture());
    task.getValue().run();
  }

  /** Returns unused local capacity without claiming a task when global capacity is exhausted. */
  @Test
  void fullGlobalCapacityDoesNotClaim() {
    when(capacity.reserve(anyString())).thenReturn(Optional.empty());
    assertFalse(dispatch());
    assertEquals(1, dispatcher.capacity().get("localAvailable"));
    verify(dao, never()).claimForDispatcher(anyInt(), anyInt(), anyInt());
    verifyNoInteractions(tasks);
  }

  /** Returns both reservations when the durable queue is empty. */
  @Test
  void emptyQueueReturnsBothReservations() {
    when(dao.claimForDispatcher(1, 0, 1)).thenReturn(List.of());
    assertFalse(dispatch());
    verify(capacity).release(eq(7), anyString());
    assertEquals(1, dispatcher.capacity().get("localAvailable"));
  }

  /** Executor rejection leaves recovery to the sweeper but returns unused capacity. */
  @Test
  void executorRejectionReturnsCapacity() {
    when(tasks.submit(any(Runnable.class))).thenThrow(new RejectedExecutionException());
    assertThrows(RejectedExecutionException.class, this::dispatch);
    verify(capacity).release(eq(7), anyString());
    assertEquals(1, dispatcher.capacity().get("localAvailable"));
    verifyNoInteractions(client);
  }

  /**
   * Maps HTTP responses to retry policy and releases only after a complete response.
   *
   * @param code ASR response status
   * @param retry whether the failure is retryable
   */
  @ParameterizedTest
  @CsvSource({
    "200,false",
    "201,false",
    "400,false",
    "404,false",
    "429,true",
    "500,true",
    "503,true"
  })
  void completedResponseMapsPolicyAndReleases(int code, boolean retry) {
    when(client.transcribe(chunk.uri())).thenReturn(new AsrClient.Response(code, "text"));
    assertTrue(dispatch());
    assertEquals(0, dispatcher.capacity().get("localAvailable"));
    complete();
    verify(dao)
        .outcome(
            chunk,
            code < 300 ? "text" : null,
            code < 300 ? null : "ASR HTTP " + code,
            retry,
            code == 429 ? 2000L : 500L,
            false);
    verify(capacity).release(eq(7), anyString());
    assertEquals(1, dispatcher.capacity().get("localAvailable"));
    assertEquals(0, dispatcher.capacity().get("active"));
  }

  /** Cancelled transport failures retry and immediately return both reservations. */
  @Test
  void cancelledTransportFailureReturnsCapacity() {
    when(client.transcribe(chunk.uri())).thenThrow(new RuntimeException("request cancelled"));
    assertTrue(dispatch());
    complete();
    var order = inOrder(client, dao, capacity);
    order.verify(client).transcribe(chunk.uri());
    order.verify(dao).outcome(chunk, null, "I/O or persistence failure", true, 1000L, false);
    order.verify(capacity).release(eq(7), anyString());
    verifyNoInteractions(timers);
    assertEquals(1, dispatcher.capacity().get("localAvailable"));
    assertEquals(0, dispatcher.capacity().get("active"));
  }

  /** Persistence failure after a complete HTTP response still returns capacity. */
  @Test
  void persistenceFailureAfterResponseStillReleases() {
    when(client.transcribe(chunk.uri())).thenReturn(new AsrClient.Response(200, "text"));
    doThrow(new RuntimeException("database unavailable"))
        .when(dao)
        .outcome(any(), any(), any(), anyBoolean(), anyLong(), anyBoolean());
    assertTrue(dispatch());
    complete();
    verify(capacity).release(eq(7), anyString());
    assertEquals(1, dispatcher.capacity().get("localAvailable"));
  }

  /** Failed durable release returns the local permit without hiding the retained shared slot. */
  @Test
  void releaseFailureDoesNotLeakLocalPermit() {
    when(client.transcribe(chunk.uri())).thenReturn(new AsrClient.Response(200, "text"));
    doThrow(new RuntimeException("database unavailable"))
        .when(capacity)
        .release(anyInt(), anyString());
    assertTrue(dispatch());
    complete();
    assertEquals(1, dispatcher.capacity().get("localAvailable"));
  }

  /** Expired executor work cannot send ASR after another attempt has reclaimed its slot. */
  @Test
  void expiredReservationDoesNotCallAsr() {
    when(capacity.isCurrent(anyInt(), anyString(), anyLong())).thenReturn(false);
    assertTrue(dispatch());
    complete();
    verifyNoInteractions(client);
    verify(dao, never()).outcome(any(), any(), any(), anyBoolean(), anyLong(), anyBoolean());
    assertEquals(1, dispatcher.capacity().get("localAvailable"));
  }

  /** Retry delay doubles and remains capped even for an extreme attempt count. */
  @Test
  void exponentialDelayIsCapped() {
    assertEquals(500L, (long) ReflectionTestUtils.invokeMethod(dispatcher, "retryDelay", 1));
    assertEquals(1000L, (long) ReflectionTestUtils.invokeMethod(dispatcher, "retryDelay", 2));
    assertEquals(
        30000L,
        (long) ReflectionTestUtils.invokeMethod(dispatcher, "retryDelay", Integer.MAX_VALUE));
  }
}
