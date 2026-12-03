package local.ambience;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import org.apache.hc.client5.http.classic.methods.HttpGet;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.springframework.stereotype.Component;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.util.UriComponentsBuilder;

/** Sends one cancellable ASR request per call; Dispatcher owns retries and capacity. */
@Component
public class AsrClient {
  private final CloseableHttpClient client;
  private final String baseUrl;
  private final ObjectMapper json = new ObjectMapper();

  /**
   * Receives the pooled transport and endpoint configuration.
   *
   * @param client HTTP transport with hidden retries and redirects disabled
   * @param settings validated ASR endpoint settings
   */
  public AsrClient(CloseableHttpClient client, ApplicationSettings settings) {
    this.client = client;
    this.baseUrl = settings.asrUrl();
  }

  /**
   * Reads one full ASR response, or cancels the HTTP request before propagating a failure.
   *
   * <p>ASSUMPTION: cancelling the HTTP request terminates server-side ASR processing before this
   * method throws. This exercise assumes a cancellation-aware provider; ordinary HTTP cancellation
   * alone does not establish that guarantee. No separate cancellation endpoint is specified or
   * invoked.
   *
   * @param audioPath audio URI encoded as a single query parameter
   * @return HTTP status and extracted transcript on success, or the UTF-8 error body
   * @throws ResourceAccessException if transport or body reading fails, after cancellation
   */
  public Response transcribe(String audioPath) {
    var uri =
        UriComponentsBuilder.fromUriString(baseUrl)
            .path("/get-asr-output")
            .queryParam("path", "{path}")
            .encode()
            .buildAndExpand(audioPath)
            .toUri();
    var request = new HttpGet(uri);
    try {
      // The response handler closes the response and returns its connection to the pool.
      return client.execute(
          request,
          response -> {
            int code = response.getCode();
            String body =
                response.getEntity() == null
                    ? ""
                    : new String(
                        response.getEntity().getContent().readAllBytes(), StandardCharsets.UTF_8);
            if (code >= 200 && code < 300) {
              var result = json.readTree(body);
              if (result == null
                  || !result.isObject()
                  || !result.path("transcript").isTextual()
                  || !result.path("path").isTextual()
                  || !audioPath.equals(result.path("path").asText())) {
                throw new IOException(
                    "Invalid ASR response: expected matching path and string transcript");
              }
              body = result.path("transcript").asText();
            }
            return new Response(code, body);
          });
    } catch (IOException failure) {
      // Cancel this request only, never the shared client or another attempt's connection.
      request.cancel();
      throw new ResourceAccessException("ASR request failed and was cancelled", failure);
    } catch (RuntimeException failure) {
      request.cancel();
      throw failure;
    }
  }

  /**
   * A fully consumed ASR response.
   *
   * @param statusCode HTTP response status
   * @param body response text decoded as UTF-8
   */
  public record Response(int statusCode, String body) {}
}
