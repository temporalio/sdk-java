package io.temporal.payload.storage.azureblobdriver.azuresdk;

import java.io.File;
import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import org.junit.rules.ExternalResource;

/** Runs Azurite's blob service with in-memory storage on a free local port. */
final class AzuriteServer extends ExternalResource {
  static final String ACCOUNT_NAME = "devstoreaccount1";
  // Azurite's well-known development account key: a public, emulator-only credential.
  static final String ACCOUNT_KEY =
      "Eby8vdM02xNOcqFlqUwJPLlmEtlCDXJ1OUzFT50uSRZ6IFsuFq2UVErCz4I6tq/K1SZFPTOtr/KBHBeksoGMGw==";

  private Process process;
  private String endpoint;

  /** Blob service endpoint, including the account name. */
  String endpoint() {
    return endpoint;
  }

  String connectionString() {
    return "DefaultEndpointsProtocol=http;AccountName="
        + ACCOUNT_NAME
        + ";AccountKey="
        + ACCOUNT_KEY
        + ";BlobEndpoint="
        + endpoint
        + ";";
  }

  @Override
  protected void before() throws Throwable {
    int port;
    try (ServerSocket socket = new ServerSocket(0, 0, InetAddress.getByName("127.0.0.1"))) {
      port = socket.getLocalPort();
    }
    endpoint = "http://127.0.0.1:" + port + "/" + ACCOUNT_NAME;
    Path workdir = Files.createTempDirectory("azurite-");
    Path log = workdir.resolve("server.log");
    List<String> command =
        new ArrayList<>(
            Arrays.asList(
                Objects.requireNonNull(
                        System.getProperty("io.temporal.testing.azurite"),
                        "Run tests through Gradle to prepare Azurite")
                    .split(File.pathSeparator)));
    command.addAll(
        Arrays.asList(
            "--blobHost",
            "127.0.0.1",
            "--blobPort",
            Integer.toString(port),
            "--inMemoryPersistence",
            // Newer clients may send service versions Azurite does not list yet.
            "--skipApiVersionCheck",
            "--disableTelemetry"));
    process =
        new ProcessBuilder(command)
            .directory(workdir.toFile())
            .redirectErrorStream(true)
            .redirectOutput(log.toFile())
            .start();
    try {
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
      while (process.isAlive() && System.nanoTime() < deadline) {
        if (isReady(port)) {
          return;
        }
        Thread.sleep(100);
      }
      throw new IOException(
          "Azurite failed to start:\n"
              + new String(Files.readAllBytes(log), StandardCharsets.UTF_8));
    } catch (Throwable error) {
      after();
      throw error;
    }
  }

  private static boolean isReady(int port) {
    try {
      HttpURLConnection connection =
          (HttpURLConnection) URI.create("http://127.0.0.1:" + port + "/").toURL().openConnection();
      connection.setConnectTimeout(1000);
      connection.setReadTimeout(1000);
      try {
        // Any HTTP response means the server is accepting requests.
        connection.getResponseCode();
        return true;
      } finally {
        connection.disconnect();
      }
    } catch (IOException e) {
      return false;
    }
  }

  @Override
  protected void after() {
    if (process == null) {
      return;
    }
    process.destroy();
    try {
      if (!process.waitFor(5, TimeUnit.SECONDS)) {
        process.destroyForcibly();
        if (!process.waitFor(5, TimeUnit.SECONDS)) {
          throw new AssertionError("Azurite did not stop");
        }
      }
    } catch (InterruptedException e) {
      process.destroyForcibly();
      Thread.currentThread().interrupt();
    }
  }
}
