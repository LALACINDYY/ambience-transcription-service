package local.ambience;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication
public class BackendApplication {
  /**
   * Bootstraps the independently deployable backend Spring Boot application.
   *
   * @param args command-line arguments passed through to Spring Boot configuration
   */
  public static void main(String[] args) {
    SpringApplication.run(BackendApplication.class, args);
  }
}
