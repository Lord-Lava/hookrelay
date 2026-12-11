package com.hookrelay.testsupport.keycloak;

import com.github.dockerjava.api.command.CreateContainerCmd;
import com.github.dockerjava.api.model.ExposedPort;
import com.github.dockerjava.api.model.PortBinding;
import com.github.dockerjava.api.model.Ports;
import com.hookrelay.testsupport.containers.IsolatedDatabase;
import com.hookrelay.testsupport.containers.SharedContainers;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.HexFormat;
import java.util.Map;
import org.testcontainers.Testcontainers;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.images.builder.ImageFromDockerfile;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.MountableFile;

/**
 * One Keycloak per test JVM, built from {@code deploy/keycloak/Dockerfile} (the optimized image of
 * the beta deployment, step A.1 of {@code docs/AUTH_PLAN.md}) with the local realm file imported.
 *
 * <p>Like {@link SharedContainers} it starts lazily on first use, under the class lock, and is
 * never stopped by a test: the Testcontainers Ryuk sidecar removes it when the JVM exits. Its
 * database is a fresh one on the shared PostgreSQL server, which Keycloak reaches through {@code
 * host.testcontainers.internal} because the shared server runs without a Testcontainers network.
 *
 * <p>Issuer. The container's HTTP listener is bound to the fixed host port {@value #HOST_PORT}, and
 * {@code KC_HOSTNAME} is {@value #FRONTEND}, so every token's {@code iss} is {@code
 * http://localhost:18180/realms/hookrelay}. Browser-side requests use {@link #frontendUrl(String)};
 * backchannel requests (token endpoint, JWKS, Admin REST API) use {@link #backchannelUrl(String)},
 * a different host string, which {@code KC_HOSTNAME_BACKCHANNEL_DYNAMIC} serves without changing
 * the issuer. A random bootstrap administrator exists in this test container only.
 */
public final class KeycloakTestContainer {

  /** The fixed host port of Keycloak's HTTP listener (the issuer's port). */
  public static final int HOST_PORT = 18180;

  /** The browser-side base URL, equal to {@code KC_HOSTNAME}. */
  public static final String FRONTEND = "http://localhost:" + HOST_PORT;

  /** The backchannel base URL: another host string for the same listener. */
  public static final String BACKCHANNEL = "http://127.0.0.1:" + HOST_PORT;

  /** The realm of the import file. */
  public static final String REALM = "hookrelay";

  /** The realm file of {@code docker-compose.yml}, imported by the test container. */
  public static final String LOCAL_REALM_FILE = "config/keycloak/hookrelay-realm.local.json";

  private static final String IMPORT_PATH = "/opt/keycloak/data/import/hookrelay-realm.json";
  private static final long MEMORY_LIMIT_BYTES = 1024L * 1024 * 1024;
  private static final Duration STARTUP_TIMEOUT = Duration.ofMinutes(5);
  private static final SecureRandom RANDOM = new SecureRandom();

  private static KeycloakTestContainer instance;

  private final ImageFromDockerfile image;
  private final IsolatedDatabase database;
  private final String adminUsername;
  private final String adminPassword;
  private final GenericContainer<?> container;

  private KeycloakTestContainer(
      ImageFromDockerfile image,
      IsolatedDatabase database,
      String adminUsername,
      String adminPassword,
      GenericContainer<?> container) {
    this.image = image;
    this.database = database;
    this.adminUsername = adminUsername;
    this.adminPassword = adminPassword;
    this.container = container;
  }

  /** Returns the shared Keycloak, building its image and starting it on first use. */
  public static synchronized KeycloakTestContainer instance() {
    if (instance == null) {
      requireFreePort(HOST_PORT);
      ImageFromDockerfile image = image();
      IsolatedDatabase database = SharedContainers.newDatabase("keycloak");
      String adminUsername = "e2e-admin-" + randomHex(4);
      String adminPassword = randomHex(24);
      GenericContainer<?> container =
          keycloak(image, database, FRONTEND)
              .withEnv("KC_BOOTSTRAP_ADMIN_USERNAME", adminUsername)
              .withEnv("KC_BOOTSTRAP_ADMIN_PASSWORD", adminPassword)
              .withCreateContainerCmdModifier(command -> {
                limitMemory(command);
                bindHttpPort(command, HOST_PORT);
              });
      container.start();
      instance =
          new KeycloakTestContainer(image, database, adminUsername, adminPassword, container);
    }
    return instance;
  }

  /**
   * A second, not yet started Keycloak of the same image against {@code database}, with the local
   * realm file to import and a random host port; the caller starts and stops it.
   */
  public GenericContainer<?> anotherContainer(IsolatedDatabase database) {
    return keycloak(image, database, "http://localhost:" + HOST_PORT)
        .withCreateContainerCmdModifier(KeycloakTestContainer::limitMemory);
  }

  public String frontendUrl(String path) {
    return FRONTEND + path;
  }

  public String backchannelUrl(String path) {
    return BACKCHANNEL + path;
  }

  /** The issuer every token of realm hookrelay carries. */
  public String issuer() {
    return FRONTEND + "/realms/" + REALM;
  }

  public IsolatedDatabase database() {
    return database;
  }

  public String adminUsername() {
    return adminUsername;
  }

  public String adminPassword() {
    return adminPassword;
  }

  public GenericContainer<?> container() {
    return container;
  }

  /** The repository root: tests run in {@code backend/}. */
  public static Path repositoryRoot() {
    Path root = Path.of(System.getProperty("user.dir")).resolve("..").normalize();
    if (!Files.isRegularFile(root.resolve("deploy/keycloak/Dockerfile"))) {
      throw new IllegalStateException("deploy/keycloak/Dockerfile not found under " + root);
    }
    return root;
  }

  private static GenericContainer<?> keycloak(
      ImageFromDockerfile image, IsolatedDatabase database, String hostname) {
    PostgreSQLContainer server = SharedContainers.postgres();
    int databasePort = server.getMappedPort(PostgreSQLContainer.POSTGRESQL_PORT);
    Testcontainers.exposeHostPorts(databasePort);
    return new GenericContainer<>(image)
        .withCommand("start", "--optimized", "--import-realm")
        .withEnv(
            Map.of(
                "KC_DB_URL",
                "jdbc:postgresql://host.testcontainers.internal:"
                    + databasePort
                    + "/"
                    + database.name(),
                "KC_DB_USERNAME",
                database.username(),
                "KC_DB_PASSWORD",
                database.password(),
                "KC_HOSTNAME",
                hostname,
                "KC_HOSTNAME_STRICT",
                "true",
                "KC_HOSTNAME_BACKCHANNEL_DYNAMIC",
                "true",
                "KC_HTTP_ENABLED",
                "true",
                "KC_HTTP_PORT",
                "8080"))
        .withCopyFileToContainer(
            MountableFile.forHostPath(repositoryRoot().resolve(LOCAL_REALM_FILE), 0644),
            IMPORT_PATH)
        .withExposedPorts(8080, 9000)
        .waitingFor(
            Wait.forHttp("/health/ready")
                .forPort(9000)
                .forStatusCode(200)
                .withStartupTimeout(STARTUP_TIMEOUT));
  }

  /**
   * The image of {@code deploy/keycloak/Dockerfile}, named by the Dockerfile's content hash and
   * kept after the JVM exits, so the build (which pulls the pinned base image) runs once per
   * Dockerfile.
   */
  private static ImageFromDockerfile image() {
    Path dockerfile = repositoryRoot().resolve("deploy/keycloak/Dockerfile");
    String tag;
    try {
      byte[] digest = MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(dockerfile));
      tag = HexFormat.of().formatHex(digest).substring(0, 16);
    } catch (IOException exception) {
      throw new UncheckedIOException("Could not read " + dockerfile, exception);
    } catch (NoSuchAlgorithmException exception) {
      throw new IllegalStateException("SHA-256 is not available", exception);
    }
    return new ImageFromDockerfile("hookrelay-keycloak-test:" + tag, false)
        .withDockerfile(dockerfile);
  }

  private static void limitMemory(CreateContainerCmd command) {
    command.getHostConfig().withMemory(MEMORY_LIMIT_BYTES);
  }

  /**
   * Binds the HTTP listener to a fixed host port, keeping the random binding of every other port.
   */
  private static void bindHttpPort(CreateContainerCmd command, int hostPort) {
    ExposedPort http = ExposedPort.tcp(8080);
    Ports ports = new Ports();
    Ports existing = command.getHostConfig().getPortBindings();
    if (existing != null) {
      existing.getBindings().entrySet().stream()
          .filter(entry -> !entry.getKey().equals(http))
          .forEach(entry -> {
            for (Ports.Binding binding : entry.getValue()) {
              ports.add(new PortBinding(binding, entry.getKey()));
            }
          });
    }
    ports.bind(http, Ports.Binding.bindIpAndPort("127.0.0.1", hostPort));
    command.getHostConfig().withPortBindings(ports);
  }

  /**
   * Fails with a clear message when {@code port} cannot be bound on the loopback interface, as
   * happens when another process takes it (for example while the container is stopped).
   */
  static void requireFreePort(int port) {
    try (ServerSocket socket = new ServerSocket(port, 1, InetAddress.getLoopbackAddress())) {
      socket.setReuseAddress(true);
    } catch (IOException exception) {
      throw new IllegalStateException(
          "Keycloak's test issuer http://localhost:"
              + port
              + " needs host port "
              + port
              + " on the loopback interface, which is in use; stop the process holding it",
          exception);
    }
  }

  private static String randomHex(int bytes) {
    byte[] value = new byte[bytes];
    RANDOM.nextBytes(value);
    return HexFormat.of().formatHex(value);
  }
}
