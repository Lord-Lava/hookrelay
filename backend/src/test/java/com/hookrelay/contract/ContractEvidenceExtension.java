package com.hookrelay.contract;

import com.hookrelay.testsupport.ContractEvidence;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.junit.jupiter.api.extension.AfterAllCallback;
import org.junit.jupiter.api.extension.AfterEachCallback;
import org.junit.jupiter.api.extension.BeforeEachCallback;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.junit.jupiter.api.extension.TestWatcher;

/**
 * Proves the proof map of {@link OpenApiContractTest} at run time (CodeRabbit PR #35, M8): a test
 * the map credits with {@code "<method> <path> <status>"} must have asserted exactly that through
 * {@code OpenApiContract} when it ran. Without it, a test that lost a case (for example the {@code
 * POST /v1/endpoints} row of a parameterized {@code 415} test) kept its credit, because only its
 * name was checked.
 *
 * <p>Registered on {@code AbstractHookRelayIntegrationTest}, so every Spring integration test names
 * itself for {@link ContractEvidence} while it runs. After the last test of a class, every test of
 * that class that the map credits and that succeeded (a failed or skipped test is already reported)
 * must have recorded each of its keys; a missing key fails the class. Running a subset with {@code
 * --tests} checks the tests that ran.
 */
public final class ContractEvidenceExtension
    implements BeforeEachCallback, AfterEachCallback, TestWatcher, AfterAllCallback {

  /** Every test method that failed, was aborted or was disabled in this JVM, by id. */
  private static final Set<String> UNSUCCESSFUL = ConcurrentHashMap.newKeySet();

  /** Every test method with at least one successful execution in this JVM, by id. */
  private static final Set<String> SUCCESSFUL = ConcurrentHashMap.newKeySet();

  @Override
  public void beforeEach(ExtensionContext context) {
    ContractEvidence.begin(id(context.getRequiredTestMethod()));
  }

  @Override
  public void afterEach(ExtensionContext context) {
    ContractEvidence.end();
  }

  @Override
  public void testSuccessful(ExtensionContext context) {
    SUCCESSFUL.add(id(context.getRequiredTestMethod()));
  }

  @Override
  public void testFailed(ExtensionContext context, Throwable cause) {
    UNSUCCESSFUL.add(id(context.getRequiredTestMethod()));
  }

  @Override
  public void testAborted(ExtensionContext context, Throwable cause) {
    UNSUCCESSFUL.add(id(context.getRequiredTestMethod()));
  }

  @Override
  public void testDisabled(ExtensionContext context, Optional<String> reason) {
    UNSUCCESSFUL.add(id(context.getRequiredTestMethod()));
  }

  @Override
  public void afterAll(ExtensionContext context) {
    List<String> missing = new ArrayList<>();
    for (Map.Entry<String, Set<String>> proof : OpenApiContractTest.requiredEvidence().entrySet()) {
      String test = proof.getKey();
      if (!declaredIn(context.getRequiredTestClass(), test)
          || !SUCCESSFUL.contains(test)
          || UNSUCCESSFUL.contains(test)) {
        continue;
      }
      proof.getValue().stream()
          .filter(key -> !ContractEvidence.recorded(test, key))
          .sorted()
          .forEach(key -> missing.add(test + " never asserted " + key));
    }
    if (!missing.isEmpty()) {
      throw new AssertionError(
          "The proof map of OpenApiContractTest credits tests with statuses they did not assert"
              + " through OpenApiContract:\n"
              + String.join("\n", missing));
    }
  }

  /** {@code "<declaring class>#<method>"}, the form of a proof-map reference. */
  static String id(Method method) {
    return method.getDeclaringClass().getName() + "#" + method.getName();
  }

  /** Whether the referenced test method is declared by {@code type} or one of its superclasses. */
  private static boolean declaredIn(Class<?> type, String test) {
    String declaringClass = test.substring(0, test.indexOf('#'));
    for (Class<?> current = type; current != null; current = current.getSuperclass()) {
      if (current.getName().equals(declaringClass)) return true;
    }
    return false;
  }
}
