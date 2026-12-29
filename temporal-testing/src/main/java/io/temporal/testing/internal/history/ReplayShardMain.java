package io.temporal.testing.internal.history;

import com.google.gson.Gson;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.*;

/** Loads the candidate SDK once, with fresh application classes and a session for each group. */
public final class ReplayShardMain {
  private static final Gson JSON = new Gson();

  private ReplayShardMain() {}

  static final class Plan {
    List<Group> groups;
    long groupTimeoutSeconds;
  }

  static final class Group {
    String factory;
    List<String> cases;
    List<String> applicationPaths;
    Map<String, String> environment;
  }

  static final class ApplicationLoader extends URLClassLoader {
    ApplicationLoader(URL[] urls) {
      super(urls, ReplayShardMain.class.getClassLoader());
    }

    @Override
    protected synchronized Class<?> loadClass(String name, boolean resolve)
        throws ClassNotFoundException {
      // The session ABI and all SDK classes absent from application output stay parent-loaded.
      if (name.equals(ReplayFactory.class.getName())
          || name.startsWith(ReplayFactory.class.getName() + "$")
          || name.equals(ReplayMain.class.getName())
          || name.equals(ReplayShardMain.class.getName())) {
        return super.loadClass(name, resolve);
      }
      Class<?> result = findLoadedClass(name);
      if (result == null) {
        try {
          result = findClass(name);
        } catch (ClassNotFoundException absent) {
          result = super.loadClass(name, false);
        }
      }
      if (resolve) {
        resolveClass(result);
      }
      return result;
    }
  }

  static List<Map<String, String>> replay(Group group) throws Exception {
    URL[] urls = new URL[group.applicationPaths.size()];
    for (int i = 0; i < urls.length; i++) {
      urls[i] = Paths.get(group.applicationPaths.get(i)).toUri().toURL();
    }
    List<Path> paths = new ArrayList<>();
    for (String value : group.cases) {
      Path path = Paths.get(value);
      Map<?, ?> manifest = ReplayMain.readManifest(path);
      if (!group.factory.equals(manifest.get("replay_factory"))
          || !group.environment.equals(manifest.get("replay_environment"))) {
        throw new IllegalArgumentException(
            "Shard group differs from recorded configuration: " + path);
      }
      paths.add(path);
    }
    for (Map.Entry<String, String> entry : group.environment.entrySet()) {
      if (!Objects.equals(entry.getValue(), System.getenv(entry.getKey()))) {
        throw new IllegalArgumentException("Replay environment mismatch: " + entry.getKey());
      }
    }
    ClassLoader previous = Thread.currentThread().getContextClassLoader();
    try (ApplicationLoader loader = new ApplicationLoader(urls)) {
      Thread.currentThread().setContextClassLoader(loader);
      return ReplayMain.replayGroup(group.factory, paths, loader);
    } finally {
      Thread.currentThread().setContextClassLoader(previous);
    }
  }

  public static void main(String[] arguments) throws Exception {
    if (arguments.length != 1) {
      throw new IllegalArgumentException("Usage: ReplayShardMain SHARD_PLAN_JSON");
    }
    Plan plan =
        JSON.fromJson(
            new String(Files.readAllBytes(Paths.get(arguments[0])), StandardCharsets.UTF_8),
            Plan.class);
    if (plan.groups == null || plan.groups.isEmpty() || plan.groupTimeoutSeconds <= 0) {
      throw new IllegalArgumentException("Shard requires groups and a positive group timeout.");
    }
    ReplayMain.verifyRuntime();
    boolean failed = false;
    for (Group group : plan.groups) {
      System.out.println("GROUP_START " + JSON.toJson(group.cases));
      ExecutorService executor =
          Executors.newSingleThreadExecutor(
              task -> {
                Thread thread = new Thread(task, "history-replay-group");
                thread.setDaemon(true);
                return thread;
              });
      try {
        List<Map<String, String>> results =
            executor.submit(() -> replay(group)).get(plan.groupTimeoutSeconds, TimeUnit.SECONDS);
        for (Map<String, String> result : results) {
          failed |= !"pass".equals(result.get("status"));
          System.out.println("RESULT " + JSON.toJson(result));
        }
        System.out.println("GROUP_END " + JSON.toJson(group.cases));
      } catch (Throwable error) {
        System.err.println("GROUP_FAILURE " + JSON.toJson(group.cases) + ": " + error);
        error.printStackTrace();
        // A timed-out group may still mutate process globals. Never reuse this JVM afterward.
        System.exit(2);
      } finally {
        executor.shutdownNow();
      }
    }
    System.exit(failed ? 1 : 0);
  }
}
