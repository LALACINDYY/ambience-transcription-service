package local.ambience;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import java.io.IOException;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicReference;
import org.apache.hc.client5.http.classic.methods.HttpGet;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.core5.http.ContentType;
import org.apache.hc.core5.http.io.HttpClientResponseHandler;
import org.apache.hc.core5.http.io.entity.StringEntity;
import org.apache.hc.core5.http.message.BasicClassicHttpResponse;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.web.client.ResourceAccessException;

/** Tests URI encoding, response handling and cancellation before a transport failure escapes. */
class AsrClientTest {
  /**
   * Creates an adapter with a controlled transport and endpoint.
   *
   * @param transport mocked HTTP transport
   * @return adapter under test
   */
  AsrClient adapter(CloseableHttpClient transport) {
    var settings = mock(ApplicationSettings.class);
    when(settings.asrUrl()).thenReturn("http://asr.test");
    return new AsrClient(transport, settings);
  }

  /**
   * Preserves UTF-8 and status codes with exactly one encoded request.
   *
   * @param code simulated HTTP status
   * @throws Exception if the response handler fails
   */
  @ParameterizedTest
  @ValueSource(ints = {200, 404, 429, 500})
  void returnsStatusAndBodyWithoutRetry(int code) throws Exception {
    var transport = mock(CloseableHttpClient.class);
    when(transport.execute(any(HttpGet.class), any(HttpClientResponseHandler.class)))
        .thenAnswer(
            call -> {
              HttpGet request = call.getArgument(0);
              assertEquals(
                  "http://asr.test/get-asr-output?path=s3%3A%2F%2Fbucket%2Fa%20b%26c%3F.wav",
                  request.getUri().toString());
              var response = new BasicClassicHttpResponse(code);
              response.setEntity(
                  new StringEntity(
                      code == 200
                          ? "{\"path\":\"s3://bucket/a b&c?.wav\",\"transcript\":\"café\"}"
                          : "café",
                      ContentType.create("text/plain", StandardCharsets.UTF_8)));
              HttpClientResponseHandler<?> handler = call.getArgument(1);
              return handler.handleResponse(response);
            });
    var result = adapter(transport).transcribe("s3://bucket/a b&c?.wav");
    assertEquals(code, result.statusCode());
    assertEquals("café", result.body());
    verify(transport).execute(any(HttpGet.class), any(HttpClientResponseHandler.class));
  }

  /**
   * Cancels both a timeout and a disconnected request before the caller may release capacity.
   *
   * @param timeout whether to simulate a timeout rather than a disconnected socket
   * @throws Exception if mock transport setup fails
   */
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void cancelsBeforePropagatingTransportFailure(boolean timeout) throws Exception {
    var transport = mock(CloseableHttpClient.class);
    var captured = new AtomicReference<HttpGet>();
    when(transport.execute(any(HttpGet.class), any(HttpClientResponseHandler.class)))
        .thenAnswer(
            call -> {
              captured.set(call.getArgument(0));
              throw timeout
                  ? new SocketTimeoutException("timed out")
                  : new IOException("disconnected");
            });
    assertThrows(ResourceAccessException.class, () -> adapter(transport).transcribe("audio"));
    assertTrue(
        captured.get().isCancelled(), "cancellation must happen before the exception escapes");
    verify(transport).execute(any(HttpGet.class), any(HttpClientResponseHandler.class));
    verify(transport, never()).close();
  }

  /**
   * A response-processing failure also cancels its own request before unwinding.
   *
   * @throws Exception if mock transport setup fails
   */
  @Test
  void cancelsBeforePropagatingRuntimeFailure() throws Exception {
    var transport = mock(CloseableHttpClient.class);
    var captured = new AtomicReference<HttpGet>();
    when(transport.execute(any(HttpGet.class), any(HttpClientResponseHandler.class)))
        .thenAnswer(
            call -> {
              captured.set(call.getArgument(0));
              throw new IllegalStateException("response processing failed");
            });
    assertThrows(IllegalStateException.class, () -> adapter(transport).transcribe("audio"));
    assertTrue(captured.get().isCancelled());
  }

  /**
   * Rejects malformed/mismatched success bodies rather than storing JSON as a transcript.
   *
   * @param body malformed provider success payload
   * @throws Exception if transport fixture setup fails
   */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "plain text",
        "{}",
        "null",
        "{\"path\":\"audio\",\"transcript\":3}",
        "{\"path\":\"other\",\"transcript\":\"text\"}"
      })
  void rejectsInvalidSuccessPayload(String body) throws Exception {
    var transport = mock(CloseableHttpClient.class);
    when(transport.execute(any(HttpGet.class), any(HttpClientResponseHandler.class)))
        .thenAnswer(
            call -> {
              var response = new BasicClassicHttpResponse(200);
              response.setEntity(new StringEntity(body, ContentType.APPLICATION_JSON));
              HttpClientResponseHandler<?> handler = call.getArgument(1);
              return handler.handleResponse(response);
            });
    assertThrows(ResourceAccessException.class, () -> adapter(transport).transcribe("audio"));
  }
}
