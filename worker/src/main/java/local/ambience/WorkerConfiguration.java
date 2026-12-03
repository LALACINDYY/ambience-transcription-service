package local.ambience;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import org.apache.hc.client5.http.config.ConnectionConfig;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder;
import org.apache.hc.core5.util.Timeout;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** Creates worker infrastructure and gives Spring ownership of its lifecycle. */
@Configuration(proxyBeanMethods = false)
public class WorkerConfiguration {
  /**
   * Creates the pooled transport without retries or redirects that could bypass capacity
   * accounting.
   *
   * @param properties validated connection and capacity settings
   * @return HTTP transport closed by Spring after dependent worker beans stop
   */
  @Bean(destroyMethod = "close")
  public CloseableHttpClient asrHttpClient(ApplicationSettings properties) {
    // Step 1: size the HTTP pool for admitted ASR calls and configure connection/response timeouts.
    // This pool is separate from the JDBC pool used for short database operations.
    return HttpClients.custom()
        .setConnectionManager(
            PoolingHttpClientConnectionManagerBuilder.create()
                .setDefaultConnectionConfig(
                    ConnectionConfig.custom()
                        .setConnectTimeout(Timeout.ofMilliseconds(properties.connectTimeoutMs()))
                        .build())
                .setMaxConnTotal(properties.localQuota())
                .setMaxConnPerRoute(properties.localQuota())
                .build())
        // Step 2: keep retry decisions in Dispatcher so transport retries cannot bypass accounting.
        .disableAutomaticRetries()
        .disableRedirectHandling()
        .setDefaultRequestConfig(
            RequestConfig.custom()
                .setResponseTimeout(Timeout.ofMilliseconds(properties.responseTimeoutMs()))
                .build())
        .build();
  }

  /**
   * Creates the virtual-thread executor; Dispatcher performs its bounded shutdown.
   *
   * @return executor for independent ASR attempts
   */
  @Bean(destroyMethod = "")
  public ExecutorService tasks() {
    // Each admitted attempt gets a virtual thread. Dispatcher limits admission before submit().
    return Executors.newVirtualThreadPerTaskExecutor();
  }

  /**
   * Creates the recovery scheduler; Dispatcher cancels timers after attempts finish.
   *
   * @return single-thread scheduler for expired-attempt recovery
   */
  @Bean(destroyMethod = "")
  public ScheduledExecutorService timers() {
    // One timer thread handles periodic recovery sweeps.
    return Executors.newSingleThreadScheduledExecutor();
  }
}
