package io.temporal.testing.internal.history;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.protobuf.Descriptors.FieldDescriptor;
import com.google.protobuf.Message;
import io.grpc.*;
import io.grpc.stub.ClientCalls;
import io.temporal.api.common.v1.WorkflowExecution;
import io.temporal.api.enums.v1.EventType;
import io.temporal.api.history.v1.HistoryEvent;
import io.temporal.api.workflowservice.v1.*;
import io.temporal.client.WorkflowClient;
import io.temporal.common.WorkflowExecutionHistory;
import io.temporal.serviceclient.Version;
import io.temporal.serviceclient.WorkflowServiceStubsOptions;
import io.temporal.testing.internal.SDKTestWorkflowRule;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.runner.Description;

/** Internal SDK-test plumbing; disabled runs do not install an interceptor or inspect Git. */
public final class HistoryCollector implements ClientInterceptor {
  private static final Gson JSON = new GsonBuilder().setPrettyPrinting().create();
  private static final List<String> SOURCE_PATHS =
      Arrays.asList(
          "temporal-sdk/src/test",
          "temporal-testing/src",
          "temporal-kotlin/src/test",
          "scripts",
          "gradle",
          "build.gradle",
          "settings.gradle",
          "gradle.properties",
          "temporal-sdk/build.gradle",
          "temporal-kotlin/build.gradle",
          "temporal-testing/build.gradle");
  private final Set<Execution> roots = Collections.synchronizedSet(new LinkedHashSet<Execution>());
  private final List<Map<String, Object>> staged = new ArrayList<>();
  private final List<byte[]> histories = new ArrayList<>();
  private final List<byte[]> protobufHistories = new ArrayList<>();
  private volatile boolean active;
  private Path repository;
  private Path destination;
  private String revision;
  private String factory;
  private String test;
  private boolean requiresNexusEndpoint;
  private String kotlinCompilerVersion;
  private List<String> kotlinCompilerArguments;
  private List<String> sourcePaths;
  private int observedExecutions;
  private int omittedWithoutCompletedTask;
  private volatile String captureAttempt;
  private ScheduleHistoryOwnership schedules;
  private volatile String scheduleFailure;

  private static final class Execution {
    final String namespace;
    final String workflow;
    final String run;

    Execution(String namespace, String workflow, String run) {
      this.namespace = namespace;
      this.workflow = workflow;
      this.run = run;
    }

    @Override
    public boolean equals(Object value) {
      if (!(value instanceof Execution)) {
        return false;
      }
      Execution other = (Execution) value;
      return namespace.equals(other.namespace)
          && workflow.equals(other.workflow)
          && run.equals(other.run);
    }

    @Override
    public int hashCode() {
      return Objects.hash(namespace, workflow, run);
    }
  }

  public static boolean enabled() {
    return HistoryCaptureOptions.enabled();
  }

  public WorkflowServiceStubsOptions install(WorkflowServiceStubsOptions options) {
    WorkflowServiceStubsOptions.Builder builder =
        options == null
            ? WorkflowServiceStubsOptions.newBuilder()
            : WorkflowServiceStubsOptions.newBuilder(options);
    List<ClientInterceptor> interceptors = new ArrayList<>();
    if (options != null && options.getGrpcClientInterceptors() != null) {
      interceptors.addAll(options.getGrpcClientInterceptors());
    }
    interceptors.add(this);
    return builder.setGrpcClientInterceptors(interceptors).build();
  }

  public void begin(Description description, boolean external, WorkflowServiceStubsOptions options)
      throws Exception {
    ExportHistory annotation = exportAnnotation(description);
    if (annotation == null) {
      return;
    }
    checkRules(description.getTestClass());
    begin(
        annotation,
        description.getClassName() + "#" + description.getMethodName(),
        external,
        options);
  }

  static ExportHistory exportAnnotation(Description description) {
    ExportHistory direct = description.getAnnotation(ExportHistory.class);
    if (direct != null
        || description.getTestClass() == null
        || description.getMethodName() == null) {
      return direct;
    }
    ExportHistory result = null;
    String identity = description.getMethodName();
    for (Method method : description.getTestClass().getMethods()) {
      ExportHistory candidate = method.getAnnotation(ExportHistory.class);
      if (candidate != null
          && (identity.equals(method.getName())
              || identity.startsWith(method.getName() + "(")
              || identity.startsWith(method.getName() + "["))) {
        if (result != null) {
          throw new IllegalArgumentException(
              "Ambiguous annotated parameterized test: " + description);
        }
        result = candidate;
      }
    }
    return result;
  }

  public void begin(
      ExportHistory annotation,
      String identity,
      boolean external,
      WorkflowServiceStubsOptions options)
      throws Exception {
    checkServer(external, options);
    String expectedVersion = System.getenv("TEMPORAL_TEST_HISTORY_EXPECTED_SDK_VERSION");
    if (expectedVersion != null && !expectedVersion.equals(Version.LIBRARY_VERSION)) {
      throw new IllegalStateException(
          "Expected producing SDK " + expectedVersion + ", loaded " + Version.LIBRARY_VERSION);
    }
    factory = annotation.value().getConstructor().getDeclaringClass().getName();
    kotlinCompilerVersion = annotation.kotlinCompilerVersion();
    kotlinCompilerArguments = Arrays.asList(annotation.kotlinCompilerArguments());
    boolean kotlin =
        Arrays.stream(annotation.value().getDeclaredAnnotations())
            .anyMatch(value -> value.annotationType().getName().equals("kotlin.Metadata"));
    if (kotlin != !kotlinCompilerVersion.isEmpty()
        || (!kotlinCompilerVersion.isEmpty()
            && !kotlinCompilerVersion.matches("[0-9]+\\.[0-9]+\\.[0-9]+"))) {
      throw new IllegalArgumentException(
          "Kotlin factories require their exact producing Kotlin compiler version");
    }
    requiresNexusEndpoint =
        ReplayFactory.WithNexusEndpoint.class.isAssignableFrom(annotation.value());
    test = identity;
    repository = Paths.get(git(Paths.get("."), "rev-parse", "--show-toplevel").trim());
    String archivedRevision = System.getenv("TEMPORAL_TEST_HISTORY_SOURCE_REVISION");
    if (archivedRevision != null) {
      if (!archivedRevision.matches("[0-9a-f]{40}")) {
        throw new IllegalArgumentException("Expected immutable archived source revision");
      }
      revision = git(repository, "rev-parse", archivedRevision + "^{commit}").trim();
      sourcePaths = replaySourcePaths(git(repository, "ls-tree", "-r", "--name-only", revision));
      verifyArchive(Paths.get(System.getenv("TEMPORAL_TEST_HISTORY_SOURCE_ROOT")));
    } else {
      revision = git(repository, "rev-parse", "HEAD").trim();
      sourcePaths = replaySourcePaths(git(repository, "ls-tree", "-r", "--name-only", revision));
      List<String> arguments =
          new ArrayList<>(Arrays.asList("status", "--porcelain", "--untracked-files=all", "--"));
      arguments.addAll(sourcePaths);
      String dirty = git(repository, arguments.toArray(new String[0]));
      if (!dirty.trim().isEmpty()) {
        throw new IllegalStateException(
            "Commit replay/test sources before exporting histories:\n" + dirty);
      }
    }
    destination = Paths.get(HistoryCaptureOptions.directory()).toAbsolutePath();
    captureAttempt = UUID.randomUUID().toString();
    schedules =
        ReplayFactory.WithOwnedSchedules.class.isAssignableFrom(annotation.value())
            ? new ScheduleHistoryOwnership(captureAttempt)
            : null;
    active = true;
  }

  static void checkRules(Class<?> testClass) {
    int sdkRules = 0;
    int sdkOrder = -1;
    List<Field> diagnosticRules = new ArrayList<>();
    List<String> ambiguous = new ArrayList<>();
    for (Class<?> type = testClass; type != null; type = type.getSuperclass()) {
      for (Field field : type.getDeclaredFields()) {
        if (field.isAnnotationPresent(org.junit.ClassRule.class)) {
          ambiguous.add(type.getName() + "#" + field.getName() + " (@ClassRule)");
        }
        if (field.isAnnotationPresent(org.junit.Rule.class)) {
          if (SDKTestWorkflowRule.class.equals(field.getType())) {
            sdkRules++;
            sdkOrder = field.getAnnotation(org.junit.Rule.class).order();
          } else if (org.junit.rules.TestName.class.equals(field.getType())) {
            diagnosticRules.add(field);
          } else {
            ambiguous.add(type.getName() + "#" + field.getName());
          }
        }
      }
      for (Method method : type.getDeclaredMethods()) {
        if (method.isAnnotationPresent(org.junit.Rule.class)
            || method.isAnnotationPresent(org.junit.ClassRule.class)) {
          ambiguous.add(type.getName() + "#" + method.getName() + "()");
        }
      }
    }
    for (Field field : diagnosticRules) {
      int order = field.getAnnotation(org.junit.Rule.class).order();
      if (sdkOrder == -1 || order == -1 || order <= sdkOrder) {
        if (!HistoryCaptureOptions.requiresHostFinalization()) {
          ambiguous.add(
              field.getDeclaringClass().getName()
                  + "#"
                  + field.getName()
                  + " (TestName must be explicitly ordered inside the SDK rule)");
        }
      }
    }
    if (sdkRules != 1 || !ambiguous.isEmpty()) {
      throw new IllegalArgumentException(
          "History export requires exactly one SDKTestWorkflowRule field; only explicitly ordered "
              + "inner TestName diagnostic fields are supported alongside it. Other @Rule or "
              + "@ClassRule fields/methods (including inherited rules and RuleChain) are unsupported. Final outer-rule "
              + "cleanup cannot be observed: "
              + testClass.getName()
              + "; SDK rules="
              + sdkRules
              + "; additional rules="
              + ambiguous);
    }
  }

  static List<String> replaySourcePaths(String tracked) {
    Set<String> paths = new LinkedHashSet<>(SOURCE_PATHS);
    java.util.regex.Pattern testRoot =
        java.util.regex.Pattern.compile(
            "^(.+/src/[^/]*test[^/]*)/", java.util.regex.Pattern.CASE_INSENSITIVE);
    for (String path : tracked.split("\n")) {
      java.util.regex.Matcher match = testRoot.matcher(path);
      if (match.find()) {
        paths.add(match.group(1));
      }
      if (path.endsWith(".gradle")) {
        paths.add(path);
      }
    }
    return new ArrayList<>(paths);
  }

  private void verifyArchive(Path root) throws Exception {
    List<String> arguments = new ArrayList<>(Arrays.asList("ls-tree", "-r", revision, "--"));
    arguments.addAll(sourcePaths);
    Set<Path> expected = new HashSet<>();
    for (String entry : git(repository, arguments.toArray(new String[0])).split("\n")) {
      if (entry.isEmpty()) {
        continue;
      }
      String[] parts = entry.split("\t", 2);
      String[] object = parts[0].split(" ");
      Path file = root.resolve(parts[1]);
      if (!"blob".equals(object[1]) || !Files.isRegularFile(file) || Files.isSymbolicLink(file)) {
        throw new IOException("Missing or unsupported archived source: " + file);
      }
      byte[] bytes = Files.readAllBytes(file);
      MessageDigest digest = MessageDigest.getInstance("SHA-1");
      digest.update(("blob " + bytes.length + "\0").getBytes(StandardCharsets.UTF_8));
      if (!hex(digest.digest(bytes)).equals(object[2])) {
        throw new IOException("Archived source differs from " + revision + ": " + file);
      }
      expected.add(file);
    }
    for (String source : sourcePaths) {
      Path path = root.resolve(source);
      if (!Files.exists(path)) {
        continue;
      }
      try (Stream<Path> files = Files.walk(path)) {
        for (Path file : files.filter(Files::isRegularFile).collect(Collectors.toList())) {
          if (!expected.contains(file)) {
            throw new IOException("Uncommitted archived source: " + file);
          }
        }
      }
    }
  }

  static void checkServer(boolean external, WorkflowServiceStubsOptions options) {
    String target = options.getTarget();
    if (!external
        || target == null
        || !target.matches("(localhost|127\\.0\\.0\\.1|\\[::1\\]):[0-9]+")
        || options.getChannel() != null
        || options.getChannelInitializer() != null
        || options.getEnableHttps()
        || options.getSslContext() != null
        || (options.getHeaders() != null && !options.getHeaders().keys().isEmpty())
        || (options.getGrpcMetadataProviders() != null
            && !options.getGrpcMetadataProviders().isEmpty())) {
      throw new IllegalArgumentException(
          "History export requires a real external local Temporal server on a literal loopback "
              + "target, without TLS, custom channels, channel initializers, headers, or metadata providers.");
    }
  }

  @Override
  public <ReqT, RespT> ClientCall<ReqT, RespT> interceptCall(
      MethodDescriptor<ReqT, RespT> method, CallOptions callOptions, Channel next) {
    return new ForwardingClientCall.SimpleForwardingClientCall<ReqT, RespT>(
        next.newCall(method, callOptions)) {
      private Message request;
      private String requestAttempt;
      private final String mutationToken = UUID.randomUUID().toString();
      private boolean trackedMutation;

      @Override
      public void sendMessage(ReqT message) {
        if (active && message instanceof Message) {
          request = (Message) message;
          requestAttempt = captureAttempt;
          if (schedules != null
              && (request instanceof PatchScheduleRequest
                  || request instanceof UpdateScheduleRequest)) {
            try {
              trackedMutation =
                  schedules.mutationStarted(
                      requestAttempt,
                      text(request, "namespace"),
                      text(request, "schedule_id"),
                      mutationToken);
            } catch (RuntimeException error) {
              scheduleFailure = error.toString();
            }
          }
          if (schedules != null && request instanceof DeleteScheduleRequest) {
            DeleteScheduleRequest delete = (DeleteScheduleRequest) request;
            try {
              if (schedules.owns(delete.getNamespace(), delete.getScheduleId())) {
                DescribeScheduleRequest describe =
                    DescribeScheduleRequest.newBuilder()
                        .setNamespace(delete.getNamespace())
                        .setScheduleId(delete.getScheduleId())
                        .build();
                DescribeScheduleResponse snapshot =
                    ClientCalls.blockingUnaryCall(
                        next,
                        WorkflowServiceGrpc.getDescribeScheduleMethod(),
                        callOptions.withDeadlineAfter(10, TimeUnit.SECONDS),
                        describe);
                schedules.described(requestAttempt, describe, snapshot, true);
              }
            } catch (RuntimeException error) {
              scheduleFailure = error.toString();
            }
          }
        }
        super.sendMessage(message);
      }

      @Override
      public void start(Listener<RespT> listener, Metadata headers) {
        super.start(
            new ForwardingClientCallListener.SimpleForwardingClientCallListener<RespT>(listener) {
              private Message response;

              @Override
              public void onMessage(RespT message) {
                if (message instanceof Message) {
                  response = (Message) message;
                }
                super.onMessage(message);
              }

              @Override
              public void onClose(Status status, Metadata trailers) {
                if (active
                    && Objects.equals(requestAttempt, captureAttempt)
                    && status.isOk()
                    && request != null
                    && response != null) {
                  try {
                    observe(method.getBareMethodName(), request, response);
                  } catch (RuntimeException error) {
                    scheduleFailure = error.toString();
                  }
                }
                if (active && Objects.equals(requestAttempt, captureAttempt) && trackedMutation) {
                  try {
                    schedules.mutationFinished(
                        requestAttempt,
                        text(request, "namespace"),
                        text(request, "schedule_id"),
                        mutationToken);
                  } catch (RuntimeException error) {
                    scheduleFailure = error.toString();
                  }
                }
                super.onClose(status, trailers);
              }
            },
            headers);
      }
    };
  }

  private void observe(String method, Message request, Message response) {
    if (request instanceof CreateScheduleRequest) {
      if (schedules == null) {
        throw new IllegalArgumentException(
            "Schedule capture requires an explicit owned-schedule factory.");
      }
      schedules.created(captureAttempt, (CreateScheduleRequest) request);
    } else if (schedules != null && request instanceof DescribeScheduleRequest) {
      schedules.described(
          captureAttempt,
          (DescribeScheduleRequest) request,
          (DescribeScheduleResponse) response,
          false);
    } else if (schedules != null && request instanceof DeleteScheduleRequest) {
      schedules.deleted(captureAttempt, (DeleteScheduleRequest) request);
    } else if (schedules != null && request instanceof PatchScheduleRequest) {
      schedules.patched(captureAttempt, (PatchScheduleRequest) request);
    } else if (schedules != null && request instanceof UpdateScheduleRequest) {
      schedules.updated(captureAttempt, (UpdateScheduleRequest) request);
    }
    if ("StartWorkflowExecution".equals(method)
        || "SignalWithStartWorkflowExecution".equals(method)
        || "ResetWorkflowExecution".equals(method)) {
      String workflow = text(request, "workflow_id");
      if (workflow.isEmpty()) {
        workflow = text(message(request, "workflow_execution"), "workflow_id");
      }
      add(text(request, "namespace"), workflow, text(response, "run_id"));
    } else if ("ExecuteMultiOperation".equals(method)) {
      List<?> requests = (List<?>) field(request, "operations");
      List<?> responses = (List<?>) field(response, "responses");
      if (requests != null && responses != null) {
        for (int i = 0; i < Math.min(requests.size(), responses.size()); i++) {
          Message start = message((Message) requests.get(i), "start_workflow");
          Message result = message((Message) responses.get(i), "start_workflow");
          if (start != null && result != null) {
            add(text(request, "namespace"), text(start, "workflow_id"), text(result, "run_id"));
          }
        }
      }
    }
  }

  private void add(String namespace, String workflow, String run) {
    if (!namespace.isEmpty() && !workflow.isEmpty() && !run.isEmpty()) {
      roots.add(new Execution(namespace, workflow, run));
    }
  }

  /**
   * Snapshot before the rule shuts down its service stubs, but publish only after teardown passes.
   */
  public void stage(WorkflowClient client) throws Exception {
    stage(client, null);
  }

  public void stage(WorkflowClient client, String nexusEndpoint) throws Exception {
    if (!active) {
      return;
    }
    if (schedules != null) {
      for (DescribeScheduleRequest request : schedules.pendingSnapshots()) {
        DescribeScheduleResponse snapshot =
            client
                .getWorkflowServiceStubs()
                .blockingStub()
                .withDeadlineAfter(10, TimeUnit.SECONDS)
                .describeSchedule(request);
        schedules.described(captureAttempt, request, snapshot, true);
      }
      checkScheduleCapture();
      for (Map.Entry<String, Set<WorkflowExecution>> entry : schedules.executions().entrySet()) {
        for (WorkflowExecution execution : entry.getValue()) {
          add(entry.getKey(), execution.getWorkflowId(), execution.getRunId());
        }
      }
    }
    checkScheduleCapture();
    if (requiresNexusEndpoint && (nexusEndpoint == null || nexusEndpoint.isEmpty())) {
      throw new IllegalArgumentException(
          "Nexus history export requires the effective endpoint from SDKTestWorkflowRule.");
    }
    if (!requiresNexusEndpoint && nexusEndpoint != null) {
      throw new IllegalArgumentException(
          "A configured Nexus endpoint requires an endpoint-aware replay factory.");
    }
    LinkedHashSet<Execution> pending;
    synchronized (roots) {
      pending = new LinkedHashSet<>(roots);
    }
    Set<Execution> visited = new HashSet<>();
    while (!pending.isEmpty()) {
      Execution key = pending.iterator().next();
      pending.remove(key);
      if (!visited.add(key)) {
        continue;
      }
      WorkflowClient scoped =
          WorkflowClient.newInstance(
              client.getWorkflowServiceStubs(),
              client.getOptions().toBuilder().setNamespace(key.namespace).build());
      WorkflowExecutionHistory history = scoped.fetchHistory(key.workflow, key.run);
      observedExecutions++;
      for (HistoryEvent event : history.getEvents()) {
        if (event.hasChildWorkflowExecutionStartedEventAttributes()) {
          WorkflowExecution child =
              event.getChildWorkflowExecutionStartedEventAttributes().getWorkflowExecution();
          String namespace = event.getChildWorkflowExecutionStartedEventAttributes().getNamespace();
          pending.add(
              new Execution(
                  namespace.isEmpty() ? key.namespace : namespace,
                  child.getWorkflowId(),
                  child.getRunId()));
        }
        for (Map.Entry<FieldDescriptor, Object> attribute : event.getAllFields().entrySet()) {
          if (attribute.getValue() instanceof Message) {
            String successor = text((Message) attribute.getValue(), "new_execution_run_id");
            if (!successor.isEmpty()) {
              pending.add(new Execution(key.namespace, key.workflow, successor));
            }
          }
        }
      }
      if (!hasCompletedTask(history)) {
        omittedWithoutCompletedTask++;
        continue;
      }
      byte[] bytes = history.toJson(true).getBytes(StandardCharsets.UTF_8);
      Map<String, Object> manifest = new LinkedHashMap<>();
      manifest.put("schema_version", 1);
      manifest.put("sdk", "java");
      manifest.put("sdk_version", Version.LIBRARY_VERSION);
      manifest.put("workflow_environment", "local");
      manifest.put("source_revision", revision);
      if (schedules != null) {
        manifest.put("schedule_ownership", schedules.evidence());
      }
      if (HistoryCaptureOptions.requiresHostFinalization()) {
        manifest.put("publication_policy", "requires_exact_host_outcome");
        manifest.put("capture_session", HistoryCaptureOptions.captureSession());
      }
      manifest.put("test_id", test);
      manifest.put("replay_factory", factory);
      manifest.put("replay_language", kotlinCompilerVersion.isEmpty() ? "java" : "kotlin");
      if (!kotlinCompilerVersion.isEmpty()) {
        manifest.put("kotlin_compiler_version", kotlinCompilerVersion);
        manifest.put("kotlin_compiler_arguments", kotlinCompilerArguments);
      }
      if (nexusEndpoint != null) {
        manifest.put("nexus_endpoint", nexusEndpoint);
      }
      Map<String, String> environment = new LinkedHashMap<>();
      for (String name :
          Arrays.asList("USE_EXTERNAL_SERVICE", "USE_DOCKER_SERVICE", "USE_VIRTUAL_THREADS")) {
        environment.put(name, Boolean.toString(Boolean.parseBoolean(System.getenv(name))));
      }
      manifest.put("replay_environment", environment);
      manifest.put("namespace", key.namespace);
      manifest.put("workflow_id", key.workflow);
      manifest.put("run_id", key.run);
      manifest.put(
          "workflow_type",
          history
              .getEvents()
              .get(0)
              .getWorkflowExecutionStartedEventAttributes()
              .getWorkflowType()
              .getName());
      manifest.put("history_sha256", digest(bytes));
      byte[] protobuf = history.getHistory().toByteArray();
      manifest.put("history_protobuf_sha256", digest(protobuf));
      manifest.put("contains_unknown_fields", hasUnknownFields(history.getHistory()));
      manifest.put("closed", isClosed(history));
      staged.add(manifest);
      histories.add(bytes);
      protobufHistories.add(protobuf);
    }
    active = false;
  }

  public void publish() throws Exception {
    checkScheduleCapture();
    for (int i = 0; i < staged.size(); i++) {
      Map<String, Object> manifest = staged.get(i);
      byte[] metadata = JSON.toJson(manifest).getBytes(StandardCharsets.UTF_8);
      Path parent =
          destination
              .resolve((String) manifest.get("sdk_version"))
              .resolve(
                  digest(
                      (revision
                              + "\n"
                              + test
                              + "\n"
                              + factory
                              + "\n"
                              + manifest.get("replay_environment"))
                          .getBytes(StandardCharsets.UTF_8)));
      Files.createDirectories(parent);
      // Fresh replay checks each execution before publication can choose representatives.
      Path target = parent.resolve(captureAttempt + "-" + i);
      if (Files.exists(target)) {
        if (!Arrays.equals(Files.readAllBytes(target.resolve("history.json")), histories.get(i))
            || !Arrays.equals(
                Files.readAllBytes(target.resolve("history.pb")), protobufHistories.get(i))
            || !Arrays.equals(Files.readAllBytes(target.resolve("manifest.json")), metadata)) {
          throw new IOException("Conflicting immutable history case: " + target);
        }
        continue;
      }
      Path temporary = Files.createTempDirectory(parent, ".staging-");
      Files.write(temporary.resolve("history.json"), histories.get(i));
      Files.write(temporary.resolve("history.pb"), protobufHistories.get(i));
      Files.write(temporary.resolve("manifest.json"), metadata);
      Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE);
      System.out.println("Exported history: " + target);
    }
    if (destination != null) {
      Map<String, Object> report = new LinkedHashMap<>();
      report.put("source_revision", revision);
      report.put("test_id", test);
      report.put("root_runs", roots.size());
      report.put("observed_executions", observedExecutions);
      report.put("omitted_without_completed_task", omittedWithoutCompletedTask);
      report.put("histories", staged.size());
      if (schedules != null) {
        report.put("schedule_ownership", schedules.evidence());
      }
      Path reports = destination.resolve("reports");
      Files.createDirectories(reports);
      Files.write(
          reports.resolve(UUID.randomUUID() + ".json"),
          JSON.toJson(report).getBytes(StandardCharsets.UTF_8));
    }
  }

  private void checkScheduleCapture() {
    if (scheduleFailure != null) {
      throw new IllegalStateException("Schedule history capture is blocked: " + scheduleFailure);
    }
    if (schedules != null) {
      schedules.evidence();
    }
  }

  public void discard() {
    active = false;
    roots.clear();
    histories.clear();
    protobufHistories.clear();
    staged.clear();
    destination = null;
    observedExecutions = 0;
    omittedWithoutCompletedTask = 0;
  }

  public static boolean hasCompletedTask(WorkflowExecutionHistory history) {
    return history.getEvents().stream()
        .anyMatch(event -> event.getEventType() == EventType.EVENT_TYPE_WORKFLOW_TASK_COMPLETED);
  }

  private static boolean isClosed(WorkflowExecutionHistory history) {
    String type = history.getEvents().get(history.getEvents().size() - 1).getEventType().name();
    return type.matches(
        "EVENT_TYPE_WORKFLOW_EXECUTION_(COMPLETED|FAILED|CANCELED|TERMINATED|TIMED_OUT|CONTINUED_AS_NEW)");
  }

  private static boolean hasUnknownFields(Message message) {
    if (!message.getUnknownFields().asMap().isEmpty()) {
      return true;
    }
    for (Object value : message.getAllFields().values()) {
      if (value instanceof Message && hasUnknownFields((Message) value)) {
        return true;
      }
      if (value instanceof List) {
        for (Object entry : (List<?>) value) {
          if (entry instanceof Message && hasUnknownFields((Message) entry)) {
            return true;
          }
        }
      }
    }
    return false;
  }

  private static Object field(Message message, String name) {
    if (message == null) {
      return null;
    }
    FieldDescriptor field = message.getDescriptorForType().findFieldByName(name);
    return field == null ? null : message.getField(field);
  }

  private static Message message(Message message, String name) {
    Object value = field(message, name);
    return value instanceof Message ? (Message) value : null;
  }

  private static String text(Message message, String name) {
    Object value = field(message, name);
    return value instanceof String ? (String) value : "";
  }

  public static String digest(byte[] bytes) throws Exception {
    return hex(MessageDigest.getInstance("SHA-256").digest(bytes));
  }

  private static String hex(byte[] hash) {
    StringBuilder result = new StringBuilder();
    for (byte value : hash) {
      result.append(String.format("%02x", value & 0xff));
    }
    return result.toString();
  }

  private static String git(Path directory, String... arguments) throws Exception {
    List<String> command = new ArrayList<>(Arrays.asList("git", "-C", directory.toString()));
    command.addAll(Arrays.asList(arguments));
    Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
    ByteArrayOutputStream output = new ByteArrayOutputStream();
    byte[] buffer = new byte[8192];
    int count;
    while ((count = process.getInputStream().read(buffer)) != -1) {
      output.write(buffer, 0, count);
    }
    if (process.waitFor() != 0) {
      throw new IOException("Git source verification failed: " + output.toString("UTF-8"));
    }
    return output.toString("UTF-8");
  }
}
