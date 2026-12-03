package local.ambience;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication
public class WorkerApplication {
  /**
   * Bootstraps the independently deployable worker Spring Boot application.
   *
   * @param args command-line arguments passed through to Spring Boot configuration
   */
  public static void main(String[] args) {
    // Step 1: create the Spring context and injected components. Once ready, Dispatcher.start()
    // starts admission and recovery; main() does not process individual jobs.
    SpringApplication.run(WorkerApplication.class, args);
  }
}
