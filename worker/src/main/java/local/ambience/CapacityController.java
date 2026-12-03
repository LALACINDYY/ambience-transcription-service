package local.ambience;

import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class CapacityController {
  private final Dispatcher dispatcher;

  /**
   * Creates the read-only worker capacity endpoint.
   *
   * @param dispatcher worker whose local and global admission state will be reported
   */
  public CapacityController(Dispatcher dispatcher) {
    this.dispatcher = dispatcher;
  }

  /**
   * Returns diagnostic admission counters for this worker and the shared slot table.
   *
   * @return current capacity fields as described by {@link Dispatcher#capacity()}
   */
  @GetMapping("/internal/capacity")
  public Map<String, Object> capacity() {
    // Read-only observation: report capacity without claiming tasks or changing any limits.
    return dispatcher.capacity();
  }
}
