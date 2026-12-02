package com.hookrelay.testsupport.tls;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;

/**
 * Per-JVM test PKI generated with the JDK's {@code keytool}; nothing is committed.
 *
 * <ul>
 *   <li>{@code receiver.p12}: EC P-256 self-signed certificate, {@code CN=receiver.test}, SAN
 *       {@code dns:receiver.test, ip:127.0.0.1}, serverAuth, valid two days.
 *   <li>{@code other.p12}: {@code CN=other.test}, SAN {@code dns:other.test} (hostname-mismatch
 *       tests).
 *   <li>{@code truststore.p12}: both certificates as trusted entries.
 * </ul>
 *
 * <p>The JDK has no public certificate-generation API ({@code sun.security.x509} is internal and
 * forbidden) and BouncyCastle would be a new dependency; {@code keytool} ships with every JDK. All
 * stores share one random password generated per run; it is passed to {@code keytool} through the
 * environment, never on the command line. Files live in a fresh temporary directory and are deleted
 * when the JVM exits.
 */
public final class TestCertificates {

  public static final String RECEIVER_ALIAS = "receiver";
  public static final String OTHER_ALIAS = "other";

  private static final String STORE_TYPE = "PKCS12";
  private static final String PASSWORD_VARIABLE = "HOOKRELAY_TEST_STORE_PASSWORD";
  private static final long KEYTOOL_TIMEOUT_SECONDS = 60;

  private static Material material;

  private TestCertificates() {}

  /** Key store holding the {@code receiver.test} private key and certificate. */
  public static KeyStore receiverKeyStore() {
    return load(material().receiverStore());
  }

  /** Key store holding the {@code other.test} private key and certificate. */
  public static KeyStore otherKeyStore() {
    return load(material().otherStore());
  }

  /** Password of every store generated in this run (also the PKCS#12 key password). */
  public static char[] keyStorePassword() {
    return material().password().toCharArray();
  }

  /** Path of the PKCS#12 trust store that trusts both receiver certificates. */
  public static Path truststorePath() {
    return material().truststore();
  }

  /** Password of {@link #truststorePath()}. */
  public static String truststorePassword() {
    return material().password();
  }

  /** Loads {@link #truststorePath()}. */
  public static KeyStore truststore() {
    return load(material().truststore());
  }

  /** Client {@link SSLContext} that trusts exactly the generated certificates. */
  public static SSLContext clientSslContext() {
    try {
      TrustManagerFactory trustManagers =
          TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
      trustManagers.init(truststore());
      SSLContext context = SSLContext.getInstance("TLS");
      context.init(null, trustManagers.getTrustManagers(), new SecureRandom());
      return context;
    } catch (GeneralSecurityException exception) {
      throw new IllegalStateException("Could not build the test client SSLContext", exception);
    }
  }

  private static synchronized Material material() {
    if (material == null) {
      material = generate();
    }
    return material;
  }

  private static Material generate() {
    try {
      Path directory = Files.createTempDirectory("hookrelay-tls-");
      directory.toFile().deleteOnExit();
      String password = randomPassword();
      Path receiver = directory.resolve("receiver.p12");
      Path other = directory.resolve("other.p12");
      Path truststore = directory.resolve("truststore.p12");
      genkeypair(directory, password, receiver, RECEIVER_ALIAS, "receiver.test", "ip:127.0.0.1");
      genkeypair(directory, password, other, OTHER_ALIAS, "other.test", null);
      trust(directory, password, receiver, RECEIVER_ALIAS, truststore);
      trust(directory, password, other, OTHER_ALIAS, truststore);
      return new Material(receiver, other, truststore, password);
    } catch (IOException exception) {
      throw new UncheckedIOException("Could not generate test certificates", exception);
    }
  }

  private static void genkeypair(
      Path directory,
      String password,
      Path store,
      String alias,
      String hostname,
      String extraSubjectAlternativeName)
      throws IOException {
    String subjectAlternativeNames =
        "SAN=dns:"
            + hostname
            + (extraSubjectAlternativeName == null ? "" : "," + extraSubjectAlternativeName);
    keytool(
        directory,
        password,
        store,
        "-genkeypair",
        "-alias",
        alias,
        "-keyalg",
        "EC",
        "-groupname",
        "secp256r1",
        "-sigalg",
        "SHA256withECDSA",
        "-dname",
        "CN=" + hostname,
        "-ext",
        subjectAlternativeNames,
        "-ext",
        "KU=digitalSignature",
        "-ext",
        "EKU=serverAuth",
        "-validity",
        "2",
        "-storetype",
        STORE_TYPE,
        "-keystore",
        store.toString(),
        "-storepass:env",
        PASSWORD_VARIABLE);
  }

  private static void trust(
      Path directory, String password, Path keyStore, String alias, Path truststore)
      throws IOException {
    Path certificate = directory.resolve(alias + ".crt");
    keytool(
        directory,
        password,
        certificate,
        "-exportcert",
        "-rfc",
        "-alias",
        alias,
        "-storetype",
        STORE_TYPE,
        "-keystore",
        keyStore.toString(),
        "-storepass:env",
        PASSWORD_VARIABLE,
        "-file",
        certificate.toString());
    keytool(
        directory,
        password,
        truststore,
        "-importcert",
        "-noprompt",
        "-alias",
        alias,
        "-file",
        certificate.toString(),
        "-storetype",
        STORE_TYPE,
        "-keystore",
        truststore.toString(),
        "-storepass:env",
        PASSWORD_VARIABLE);
  }

  private static void keytool(Path directory, String password, Path output, String... arguments)
      throws IOException {
    List<String> command = new ArrayList<>();
    command.add(keytoolExecutable().toString());
    command.addAll(List.of(arguments));
    Path log = Files.createTempFile(directory, "keytool-", ".log");
    log.toFile().deleteOnExit();
    output.toFile().deleteOnExit();
    ProcessBuilder builder =
        new ProcessBuilder(command)
            .directory(directory.toFile())
            .redirectErrorStream(true)
            .redirectOutput(log.toFile());
    builder.environment().put(PASSWORD_VARIABLE, password);
    Process process = builder.start();
    process.getOutputStream().close();
    try {
      if (!process.waitFor(KEYTOOL_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
        process.destroyForcibly();
        throw new IllegalStateException(
            "keytool " + arguments[0] + " timed out after " + KEYTOOL_TIMEOUT_SECONDS + " s");
      }
    } catch (InterruptedException exception) {
      process.destroyForcibly();
      Thread.currentThread().interrupt();
      throw new IllegalStateException("Interrupted running keytool " + arguments[0], exception);
    }
    if (process.exitValue() != 0) {
      throw new IllegalStateException(
          "keytool "
              + arguments[0]
              + " failed with exit code "
              + process.exitValue()
              + ": "
              + Files.readString(log, StandardCharsets.UTF_8));
    }
  }

  private static Path keytoolExecutable() {
    boolean windows =
        System.getProperty("os.name", "").toLowerCase(Locale.ROOT).startsWith("windows");
    return Path.of(System.getProperty("java.home"), "bin", windows ? "keytool.exe" : "keytool");
  }

  private static KeyStore load(Path path) {
    try (InputStream input = Files.newInputStream(path)) {
      KeyStore store = KeyStore.getInstance(STORE_TYPE);
      store.load(input, material().password().toCharArray());
      return store;
    } catch (IOException exception) {
      throw new UncheckedIOException("Could not read " + path, exception);
    } catch (GeneralSecurityException exception) {
      throw new IllegalStateException("Could not load " + path, exception);
    }
  }

  private static String randomPassword() {
    byte[] bytes = new byte[24];
    new SecureRandom().nextBytes(bytes);
    return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
  }

  private record Material(Path receiverStore, Path otherStore, Path truststore, String password) {

    @Override
    public String toString() {
      return "Material[" + receiverStore.getParent() + "]";
    }
  }
}
