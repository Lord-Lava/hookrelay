package com.hookrelay.testsupport.containers;

import com.github.dockerjava.api.DockerClient;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.GenericContainer;

/**
 * Freezes a running test container with {@code docker pause} until {@link #close()} (remediation
 * step R9.1). A paused container keeps its network and its mapped ports: the Docker port proxy
 * still accepts TCP connections, but the process never answers. To a client this is a hung server,
 * not a refused connection, and recovery after {@link #close()} exercises reconnection, not
 * reconfiguration ({@code stop()}/{@code start()} would change the mapped ports of a {@link
 * SharedContainers} container).
 *
 * <p>Use it in {@code try}-with-resources, so the container is resumed also after a failed
 * assertion; {@link #close()} is idempotent. The shared containers serve every test class of the
 * JVM, which Gradle runs one at a time, so a pause affects only the running test.
 */
public final class ContainerPause implements AutoCloseable {

  private final DockerClient docker;
  private final String containerId;
  private boolean paused;

  private ContainerPause(DockerClient docker, String containerId) {
    this.docker = docker;
    this.containerId = containerId;
  }

  /** Pauses {@code container} and returns the handle that resumes it. */
  public static ContainerPause pause(GenericContainer<?> container) {
    ContainerPause pause =
        new ContainerPause(DockerClientFactory.instance().client(), container.getContainerId());
    pause.docker.pauseContainerCmd(pause.containerId).exec();
    pause.paused = true;
    return pause;
  }

  /** Whether the container is paused by this handle. */
  public synchronized boolean isPaused() {
    return paused;
  }

  /** Resumes the container; does nothing when it is already resumed. */
  @Override
  public synchronized void close() {
    if (paused) {
      docker.unpauseContainerCmd(containerId).exec();
      paused = false;
    }
  }
}
