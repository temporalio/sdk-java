package io.temporal.internal.worker;

import static io.temporal.serviceclient.MetricsType.TEMPORAL_LONG_REQUEST;
import static io.temporal.serviceclient.MetricsType.TEMPORAL_LONG_REQUEST_FAILURE;
import static io.temporal.serviceclient.MetricsType.TEMPORAL_LONG_REQUEST_LATENCY;
import static io.temporal.serviceclient.MetricsType.TEMPORAL_REQUEST;
import static io.temporal.serviceclient.MetricsType.TEMPORAL_REQUEST_FAILURE;
import static io.temporal.serviceclient.MetricsType.TEMPORAL_REQUEST_LATENCY;
import static io.temporal.testUtils.Eventually.assertEventually;
import static org.junit.Assert.*;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mockStatic;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.AppenderBase;
import com.google.protobuf.ByteString;
import com.google.protobuf.util.Timestamps;
import com.uber.m3.tally.RootScopeBuilder;
import com.uber.m3.tally.Scope;
import io.grpc.Status;
import io.grpc.stub.StreamObserver;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Tag;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.temporal.api.common.v1.Payload;
import io.temporal.api.enums.v1.TaskQueueKind;
import io.temporal.api.nexus.v1.Request;
import io.temporal.api.nexus.v1.StartOperationRequest;
import io.temporal.api.nexusservices.workerservice.v1.ExecuteCommandsRequest;
import io.temporal.api.nexusservices.workerservice.v1.ExecuteCommandsResponse;
import io.temporal.api.worker.v1.CancelActivityCommand;
import io.temporal.api.worker.v1.WorkerCommand;
import io.temporal.api.workflowservice.v1.*;
import io.temporal.common.reporter.MicrometerClientStatsReporter;
import io.temporal.internal.common.env.EnvironmentVariableUtils;
import io.temporal.internal.logging.PrefixedMdc;
import io.temporal.internal.retryer.GrpcRetryer;
import io.temporal.internal.testservice.InProcessGRPCServer;
import io.temporal.serviceclient.MetricsTag;
import io.temporal.serviceclient.WorkflowServiceStubs;
import io.temporal.serviceclient.WorkflowServiceStubsOptions;
import io.temporal.worker.MetricsType;
import java.time.Duration;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import org.junit.Test;
import org.mockito.MockedStatic;
import org.slf4j.LoggerFactory;

public class WorkerCommandMetricsTest {
  private enum RpcOutcome {
    SUCCESS,
    RETRY_SUCCESS,
    TERMINAL_FAILURE
  }

  @Test
  public void commandWorkerReportsRpcMetricsWithoutApplicationWorkerMetrics() throws Exception {
    runCommandWorker(RpcOutcome.SUCCESS, null);
  }

  @Test
  public void commandWorkerReportsApplicationWorkerMetricsWhenEnabled() throws Exception {
    runCommandWorker(RpcOutcome.SUCCESS, "true");
  }

  @Test
  public void commandWorkerFailureLogsIdentifyControlQueue() throws Exception {
    runCommandWorker(RpcOutcome.TERMINAL_FAILURE, null);
  }

  @Test
  public void commandWorkerRetryLogsIdentifyControlQueue() throws Exception {
    runCommandWorker(RpcOutcome.RETRY_SUCCESS, null);
  }

  private void runCommandWorker(RpcOutcome outcome, String metricsEnvValue) throws Exception {
    boolean failRpcs = outcome != RpcOutcome.SUCCESS;
    String namespace = "test-namespace";
    String queue = "temporal-sys/worker-commands/test-namespace/test-group";
    ByteString taskToken = ByteString.copyFromUtf8("test-token");
    ExecuteCommandsRequest commands =
        failRpcs
            ? ExecuteCommandsRequest.getDefaultInstance()
            : ExecuteCommandsRequest.newBuilder()
                .addCommands(
                    WorkerCommand.newBuilder()
                        .setCancelActivity(
                            CancelActivityCommand.newBuilder().setTaskToken(taskToken)))
                .build();
    CompletableFuture<PollNexusTaskQueueRequest> pollRequest = new CompletableFuture<>();
    CompletableFuture<RespondNexusTaskCompletedRequest> replyRequest = new CompletableFuture<>();
    AtomicInteger polls = new AtomicInteger();
    AtomicInteger replies = new AtomicInteger();
    CompletableFuture<String> pollFailure = new CompletableFuture<>();
    CompletableFuture<String> replyFailure = new CompletableFuture<>();
    CompletableFuture<String> replyRetry = new CompletableFuture<>();
    CompletableFuture<String> replyFinal = new CompletableFuture<>();
    Logger pollLogger = (Logger) LoggerFactory.getLogger(BasePoller.class);
    Logger replyLogger = (Logger) LoggerFactory.getLogger(NexusWorker.class);
    Logger retryLogger = (Logger) LoggerFactory.getLogger(GrpcRetryer.class);
    Level previousRetryLevel = retryLogger.getLevel();
    AppenderBase<ILoggingEvent> appender =
        new AppenderBase<ILoggingEvent>() {
          @Override
          protected void append(ILoggingEvent event) {
            String message = event.getFormattedMessage();
            if (message.startsWith("Failure in poller thread")) {
              pollFailure.complete(message);
            } else if (message.startsWith("Failure during reporting of nexus task result")) {
              replyFailure.complete(message);
            } else if (message.startsWith("Retrying after failure")) {
              replyRetry.complete(message);
            } else if (message.startsWith("Final exception, throwing")) {
              replyFinal.complete(message);
            }
          }
        };
    InProcessGRPCServer server =
        new InProcessGRPCServer(
            Collections.singletonList(
                new WorkflowServiceGrpc.WorkflowServiceImplBase() {
                  @Override
                  public void getSystemInfo(
                      GetSystemInfoRequest request,
                      StreamObserver<GetSystemInfoResponse> observer) {
                    observer.onNext(GetSystemInfoResponse.getDefaultInstance());
                    observer.onCompleted();
                  }

                  @Override
                  public void pollNexusTaskQueue(
                      PollNexusTaskQueueRequest request,
                      StreamObserver<PollNexusTaskQueueResponse> observer) {
                    int index = polls.getAndIncrement();
                    if (failRpcs && index == 0) {
                      Status status =
                          outcome == RpcOutcome.RETRY_SUCCESS
                              ? Status.UNAVAILABLE
                              : Status.INVALID_ARGUMENT;
                      observer.onError(status.asRuntimeException());
                    } else if (index == (failRpcs ? 1 : 0)) {
                      pollRequest.complete(request);
                      observer.onNext(
                          PollNexusTaskQueueResponse.newBuilder()
                              .setTaskToken(taskToken)
                              .setRequest(
                                  Request.newBuilder()
                                      .setScheduledTime(
                                          Timestamps.fromMillis(System.currentTimeMillis()))
                                      .setStartOperation(
                                          StartOperationRequest.newBuilder()
                                              .setService("test-service")
                                              .setOperation("test-operation")
                                              .setPayload(
                                                  Payload.newBuilder()
                                                      .setData(commands.toByteString()))))
                              .build());
                      observer.onCompleted();
                    }
                  }

                  @Override
                  public void respondNexusTaskCompleted(
                      RespondNexusTaskCompletedRequest request,
                      StreamObserver<RespondNexusTaskCompletedResponse> observer) {
                    if (outcome == RpcOutcome.RETRY_SUCCESS && replies.getAndIncrement() == 0) {
                      observer.onError(Status.UNAVAILABLE.asRuntimeException());
                      return;
                    }
                    replyRequest.complete(request);
                    if (outcome == RpcOutcome.TERMINAL_FAILURE) {
                      observer.onError(Status.INVALID_ARGUMENT.asRuntimeException());
                      return;
                    }
                    observer.onNext(RespondNexusTaskCompletedResponse.getDefaultInstance());
                    observer.onCompleted();
                  }
                }));
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    Scope scope =
        new RootScopeBuilder()
            .reporter(new MicrometerClientStatsReporter(registry))
            .reportEvery(com.uber.m3.util.Duration.ofMillis(10));
    WorkflowServiceStubs stubs =
        WorkflowServiceStubs.newServiceStubs(
            WorkflowServiceStubsOptions.newBuilder()
                .setChannel(server.getChannel())
                .setMetricsScope(scope)
                .build());
    SuspendableWorker worker;
    try (MockedStatic<EnvironmentVariableUtils> env =
        mockStatic(EnvironmentVariableUtils.class, CALLS_REAL_METHODS)) {
      env.when(() -> EnvironmentVariableUtils.readString("TEMPORAL_ENABLE_WORKER_COMMAND_METRICS"))
          .thenReturn(metricsEnvValue);
      worker =
          WorkerCommandTaskHandler.newWorkerCommandWorker(
              stubs,
              namespace,
              "test-worker",
              "test-group",
              ignored -> true,
              scope.tagged(MetricsTag.defaultTags(namespace)),
              new NamespaceCapabilities(),
              new PrefixedMdc(null));
    }

    if (failRpcs) {
      appender.start();
      pollLogger.addAppender(appender);
      replyLogger.addAppender(appender);
      retryLogger.addAppender(appender);
      retryLogger.setLevel(Level.DEBUG);
    }
    try (ShutdownManager shutdownManager = new ShutdownManager()) {
      stubs.healthCheck();
      stubs.blockingStub().getSystemInfo(GetSystemInfoRequest.getDefaultInstance());
      assertTrue(worker.start());
      try {
        PollNexusTaskQueueRequest poll = pollRequest.get(5, TimeUnit.SECONDS);
        assertEquals(queue, poll.getTaskQueue().getName());
        assertEquals(TaskQueueKind.TASK_QUEUE_KIND_WORKER_COMMANDS, poll.getTaskQueue().getKind());
        RespondNexusTaskCompletedRequest reply = replyRequest.get(5, TimeUnit.SECONDS);
        assertEquals(taskToken, reply.getTaskToken());
        Payload payload = reply.getResponse().getStartOperation().getSyncSuccess().getPayload();
        assertEquals(
            ByteString.copyFromUtf8("binary/protobuf"), payload.getMetadataOrThrow("encoding"));
        assertEquals(
            ByteString.copyFromUtf8(
                "temporal.api.nexusservices.workerservice.v1.ExecuteCommandsResponse"),
            payload.getMetadataOrThrow("messageType"));
        assertEquals(
            ByteString.copyFromUtf8("true"),
            payload.getMetadataOrThrow("__temporal_system_payload"));
        ExecuteCommandsResponse commandsResponse =
            ExecuteCommandsResponse.parseFrom(payload.getData());
        assertEquals(commands.getCommandsCount(), commandsResponse.getResultsCount());
        if (!failRpcs) {
          assertTrue(commandsResponse.getResults(0).hasCancelActivity());
        }
        if (failRpcs) {
          assertTrue(pollFailure.get(5, TimeUnit.SECONDS), pollFailure.get().contains(queue));
        }
        if (outcome == RpcOutcome.TERMINAL_FAILURE) {
          assertTrue(replyFailure.get(5, TimeUnit.SECONDS), replyFailure.get().contains(queue));
          assertTrue(replyFinal.get(5, TimeUnit.SECONDS), replyFinal.get().contains(queue));
        } else if (outcome == RpcOutcome.RETRY_SUCCESS) {
          assertTrue(replyRetry.get(5, TimeUnit.SECONDS), replyRetry.get().contains(queue));
        }

        assertEventually(
            Duration.ofSeconds(5),
            () -> {
              assertNotNull(registry.find(TEMPORAL_LONG_REQUEST).counter());
              Set<String> expectedWorkerTaskQueues =
                  metricsEnvValue != null
                      ? Collections.singleton(poll.getTaskQueue().getName())
                      : Collections.emptySet();
              for (String metric :
                  Arrays.asList(
                      MetricsType.WORKER_TASK_SLOTS_AVAILABLE,
                      MetricsType.WORKER_TASK_SLOTS_USED,
                      MetricsType.WORKER_START_COUNTER,
                      MetricsType.POLLER_START_COUNTER,
                      MetricsType.NUM_POLLERS,
                      MetricsType.NEXUS_SCHEDULE_TO_START_LATENCY,
                      MetricsType.NEXUS_EXEC_LATENCY,
                      MetricsType.NEXUS_TASK_E2E_LATENCY)) {
                assertEquals(
                    metric,
                    expectedWorkerTaskQueues,
                    registry.find(metric).meters().stream()
                        .map(meter -> meter.getId().getTag(MetricsTag.TASK_QUEUE))
                        .collect(Collectors.toSet()));
              }
              assertNotNull(
                  registry
                      .find(TEMPORAL_LONG_REQUEST)
                      .tags(
                          MetricsTag.WORKER_COMMANDS,
                          "true",
                          MetricsTag.TASK_QUEUE,
                          MetricsTag.DEFAULT_VALUE)
                      .counter());
              assertNotNull(
                  registry
                      .find(TEMPORAL_LONG_REQUEST_LATENCY)
                      .tags(
                          MetricsTag.WORKER_COMMANDS,
                          "true",
                          MetricsTag.TASK_QUEUE,
                          MetricsTag.DEFAULT_VALUE)
                      .timer());
              Counter commandReply =
                  registry
                      .find(TEMPORAL_REQUEST)
                      .tags(
                          MetricsTag.WORKER_COMMANDS,
                          "true",
                          MetricsTag.OPERATION_NAME,
                          "RespondNexusTaskCompleted",
                          MetricsTag.TASK_QUEUE,
                          MetricsTag.DEFAULT_VALUE)
                      .counter();
              Counter regularRequest =
                  registry
                      .find(TEMPORAL_REQUEST)
                      .tags(
                          MetricsTag.WORKER_COMMANDS,
                          "false",
                          MetricsTag.OPERATION_NAME,
                          "GetSystemInfo")
                      .counter();
              Counter healthCheck =
                  registry
                      .find(TEMPORAL_REQUEST)
                      .tags(
                          MetricsTag.WORKER_COMMANDS,
                          "false",
                          MetricsTag.OPERATION_NAME,
                          MetricsTag.DEFAULT_VALUE)
                      .counter();
              assertNotNull(commandReply);
              assertNotNull(regularRequest);
              assertNotNull("Health checks must also report worker_commands=false", healthCheck);
              if (failRpcs) {
                assertCommandFailureMetric(
                    registry, TEMPORAL_LONG_REQUEST_FAILURE, "PollNexusTaskQueue");
                assertCommandFailureMetric(
                    registry, TEMPORAL_REQUEST_FAILURE, "RespondNexusTaskCompleted");
              }
              List<String> regularTagKeys =
                  regularRequest.getId().getTags().stream()
                      .map(Tag::getKey)
                      .collect(Collectors.toList());
              assertEquals(
                  regularTagKeys,
                  commandReply.getId().getTags().stream()
                      .map(Tag::getKey)
                      .collect(Collectors.toList()));
              assertEquals(
                  regularTagKeys,
                  healthCheck.getId().getTags().stream()
                      .map(Tag::getKey)
                      .collect(Collectors.toList()));
              assertNotNull(
                  registry
                      .find(TEMPORAL_REQUEST_LATENCY)
                      .tags(
                          MetricsTag.WORKER_COMMANDS,
                          "true",
                          MetricsTag.OPERATION_NAME,
                          "RespondNexusTaskCompleted",
                          MetricsTag.TASK_QUEUE,
                          MetricsTag.DEFAULT_VALUE)
                      .timer());
              assertFalse(
                  registry.getMeters().stream()
                      .filter(
                          meter ->
                              metricsEnvValue == null
                                  || meter.getId().getTag(MetricsTag.WORKER_COMMANDS) != null)
                      .flatMap(meter -> meter.getId().getTags().stream())
                      .anyMatch(tag -> queue.equals(tag.getValue())));
            });
      } finally {
        worker.shutdown(shutdownManager, true).get(5, TimeUnit.SECONDS);
      }
    } finally {
      if (failRpcs) {
        pollLogger.detachAppender(appender);
        replyLogger.detachAppender(appender);
        retryLogger.detachAppender(appender);
        retryLogger.setLevel(previousRetryLevel);
        appender.stop();
      }
      stubs.shutdownNow();
      server.shutdownNow();
      scope.close();
    }
  }

  private static void assertCommandFailureMetric(
      SimpleMeterRegistry registry, String metric, String operation) {
    assertNotNull(
        registry
            .find(metric)
            .tags(
                MetricsTag.OPERATION_NAME,
                operation,
                MetricsTag.WORKER_COMMANDS,
                "true",
                MetricsTag.TASK_QUEUE,
                MetricsTag.DEFAULT_VALUE)
            .counter());
  }
}
