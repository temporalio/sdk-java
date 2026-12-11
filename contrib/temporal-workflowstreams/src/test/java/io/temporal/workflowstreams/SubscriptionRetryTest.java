package io.temporal.workflowstreams;

import com.google.protobuf.Any;
import com.google.rpc.Code;
import io.grpc.StatusRuntimeException;
import io.grpc.protobuf.StatusProto;
import io.temporal.api.common.v1.WorkflowExecution;
import io.temporal.api.errordetails.v1.WorkflowNotReadyFailure;
import io.temporal.client.WorkflowClient;
import io.temporal.client.WorkflowClientOptions;
import io.temporal.client.WorkflowStub;
import io.temporal.client.WorkflowUpdateHandle;
import io.temporal.common.converter.DataConverter;
import io.temporal.common.converter.DefaultDataConverter;
import io.temporal.common.interceptors.WorkflowClientCallsInterceptor;
import io.temporal.common.interceptors.WorkflowClientCallsInterceptorBase;
import io.temporal.common.interceptors.WorkflowClientInterceptorBase;
import io.temporal.testing.internal.SDKTestWorkflowRule;
import io.temporal.workflowstreams.SubscribeTestWorkflows.SubscribeHostWorkflow;
import io.temporal.workflowstreams.SubscribeTestWorkflows.SubscribeHostWorkflowImpl;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import org.junit.After;
import org.junit.Assert;
import org.junit.Rule;
import org.junit.Test;

/** Error handling for transient poll failures, injected through a client interceptor. */
public class SubscriptionRetryTest {
  private static final DataConverter DC = DefaultDataConverter.STANDARD_INSTANCE;
  private static final long TIMEOUT_MS = 15_000;
  private static final SubscribeOptions FAST_POLL =
      SubscribeOptions.newBuilder().setPollCooldown(Duration.ofMillis(50)).build();

  @Rule
  public SDKTestWorkflowRule testWorkflowRule =
      SDKTestWorkflowRule.newBuilder().setWorkflowTypes(SubscribeHostWorkflowImpl.class).build();

  /** Fails the first {@code failures} poll admissions with the supplied error. */
  private static class FailingPollInterceptor extends WorkflowClientInterceptorBase {
    final AtomicInteger remaining;
    final AtomicInteger polls = new AtomicInteger();
    final Supplier<RuntimeException> error;

    FailingPollInterceptor(int failures, Supplier<RuntimeException> error) {
      this.remaining = new AtomicInteger(failures);
      this.error = error;
    }

    @Override
    public WorkflowClientCallsInterceptor workflowClientCallsInterceptor(
        WorkflowClientCallsInterceptor next) {
      return new WorkflowClientCallsInterceptorBase(next) {
        @Override
        public <R> WorkflowUpdateHandle<R> startUpdate(StartUpdateInput<R> input) {
          if (WorkflowStreamConstants.POLL_UPDATE_NAME.equals(input.getUpdateName())) {
            polls.incrementAndGet();
            if (remaining.getAndDecrement() > 0) {
              throw error.get();
            }
          }
          return super.startUpdate(input);
        }
      };
    }
  }

  private WorkflowStreamClient streamClient;

  @After
  public void closeStreamClient() {
    if (streamClient != null) {
      streamClient.close();
    }
  }

  private static class RecordingListener implements WorkflowStreamListener {
    final List<String> items = new CopyOnWriteArrayList<>();
    final CountDownLatch firstItem = new CountDownLatch(1);
    final CountDownLatch failed = new CountDownLatch(1);
    final AtomicReference<Throwable> error = new AtomicReference<>();

    @Override
    public CompletionStage<Void> onNext(WorkflowStreamItem item) {
      items.add(DC.fromPayload(item.getPayload(), String.class, String.class));
      firstItem.countDown();
      return null;
    }

    @Override
    public void onError(Throwable failure) {
      error.set(failure);
      failed.countDown();
    }

    @Override
    public void onCompleted() {}
  }

  private static StatusRuntimeException failedPrecondition(boolean workflowNotReady) {
    com.google.rpc.Status.Builder status =
        com.google.rpc.Status.newBuilder()
            .setCode(Code.FAILED_PRECONDITION_VALUE)
            .setMessage(
                "Unable to perform workflow execution update due to Workflow Task in failed"
                    + " state.");
    if (workflowNotReady) {
      status.addDetails(Any.pack(WorkflowNotReadyFailure.getDefaultInstance()));
    }
    return StatusProto.toStatusRuntimeException(status.build());
  }

  private WorkflowClient clientWith(FailingPollInterceptor interceptor) {
    WorkflowClientOptions options =
        WorkflowClientOptions.newBuilder(testWorkflowRule.getWorkflowClient().getOptions())
            .setInterceptors(interceptor)
            .build();
    return WorkflowClient.newInstance(testWorkflowRule.getWorkflowServiceStubs(), options);
  }

  private WorkflowStub startHostWorkflow() {
    SubscribeHostWorkflow workflow =
        testWorkflowRule.newWorkflowStubTimeoutOptions(SubscribeHostWorkflow.class);
    WorkflowExecution execution = WorkflowClient.start(workflow::execute, null);
    return testWorkflowRule.getWorkflowClient().newUntypedWorkflowStub(execution.getWorkflowId());
  }

  private RecordingListener subscribeAndPublish(
      WorkflowStub stub, FailingPollInterceptor interceptor) throws Exception {
    streamClient =
        WorkflowStreamClient.newInstance(
            clientWith(interceptor),
            stub.getExecution().getWorkflowId(),
            WorkflowStreamClientOptions.newBuilder()
                .setBatchInterval(Duration.ofMillis(100))
                .build());
    stub.signal("publishLocal", "evt", "a");
    RecordingListener listener = new RecordingListener();
    streamClient.subscribe(FAST_POLL, listener);
    return listener;
  }

  @Test
  public void testRetriesPollOnWorkflowNotReady() throws Exception {
    WorkflowStub stub = startHostWorkflow();
    FailingPollInterceptor interceptor =
        new FailingPollInterceptor(3, () -> failedPrecondition(true));
    RecordingListener listener = subscribeAndPublish(stub, interceptor);

    Assert.assertTrue(
        "item not delivered after WorkflowNotReady",
        listener.firstItem.await(TIMEOUT_MS, TimeUnit.MILLISECONDS));
    Assert.assertEquals("a", listener.items.get(0));
    Assert.assertNull(listener.error.get());
    Assert.assertTrue(interceptor.polls.get() >= 4);

    stub.signal("finish");
    stub.getResult(Void.class);
  }

  @Test
  public void testSurfacesOtherFailedPreconditionOnRunningWorkflow() throws Exception {
    WorkflowStub stub = startHostWorkflow();
    FailingPollInterceptor interceptor =
        new FailingPollInterceptor(Integer.MAX_VALUE, () -> failedPrecondition(false));
    RecordingListener listener = subscribeAndPublish(stub, interceptor);

    Assert.assertTrue(
        "error not surfaced", listener.failed.await(TIMEOUT_MS, TimeUnit.MILLISECONDS));
    Assert.assertTrue(listener.items.isEmpty());
    Assert.assertEquals(1, interceptor.polls.get());

    stub.signal("finish");
    stub.getResult(Void.class);
  }
}
