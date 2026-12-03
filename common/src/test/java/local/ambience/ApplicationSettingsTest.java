package local.ambience;

import static org.junit.jupiter.api.Assertions.*;

import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.boot.context.properties.bind.*;
import org.springframework.core.env.*;
import org.springframework.core.io.support.ResourcePropertySource;

/** Tests centralized configuration binding and fail-fast validation without infrastructure. */
class ApplicationSettingsTest {
  /**
   * Loads canonical defaults and applies one explicit test override.
   *
   * @param values overrides for the test
   * @return validated configuration
   * @throws Exception if defaults cannot be read or binding fails
   */
  ApplicationSettings bind(Map<String, Object> values) throws Exception {
    var env = new StandardEnvironment();
    env.getPropertySources().remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME);
    env.getPropertySources().remove(StandardEnvironment.SYSTEM_PROPERTIES_PROPERTY_SOURCE_NAME);
    env.getPropertySources().addLast(new ResourcePropertySource("classpath:ambience.properties"));
    env.getPropertySources().addFirst(new MapPropertySource("test", values));
    return Binder.get(env).bind("ambience", ApplicationSettings.class).get();
  }

  /** Local quota inherits an explicit global limit unless separately configured. */
  @Test
  void localQuotaInheritsGlobalQuota() throws Exception {
    var settings = bind(Map.of("ambience.global-quota", 150));
    assertEquals(150, settings.localQuota());
    assertEquals(1, settings.dispatcherThreads());
  }

  /**
   * Invalid bounds prevent startup rather than failing during request processing.
   *
   * @param key configuration key suffix
   * @param value invalid configuration value
   */
  @ParameterizedTest
  @CsvSource({
    "global-quota,0",
    "slot-timeout-ms,0",
    "slot-timeout-ms,15000",
    "dispatcher-threads,0",
    "local-quota,101",
    "retry-jitter-ms,-1",
    "max-attempts,0",
    "poll-min-ms,1001",
    "retry-base-ms,30001",
    "default-page-size,201",
    "response-timeout-ms,30000",
    "asr-url,ftp://asr",
    "max-chunks-per-job,0"
  })
  void rejectsInvalidPolicy(String key, String value) {
    assertThrows(BindException.class, () -> bind(Map.of("ambience." + key, value)));
  }
}
