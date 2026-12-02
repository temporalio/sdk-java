package io.temporal.internal.replay;

import com.google.protobuf.Message;
import io.temporal.api.workflowservice.v1.PollWorkflowTaskQueueResponse;
import io.temporal.common.CancellationToken;
import io.temporal.internal.payload.storage.ExternalStorageRunner;
import io.temporal.internal.payload.storage.StorageOperationMetrics;
import io.temporal.internal.worker.SingleWorkerOptions;
import java.util.concurrent.CancellationException;
import javax.annotation.Nullable;

/**
 * Retrieves the stored payloads of one workflow run's tasks and history pages. A run's tasks and
 * pages are passed to it in history order.
 */
public final class WorkflowRunStorage {
  private final @Nullable ExternalStorageRunner runner;
  private final CancellationToken<CancellationException> cancellationToken;

  WorkflowRunStorage(SingleWorkerOptions options) {
    this.runner = options.getExternalStorageRunner();
    this.cancellationToken = options.getStorageCancellation();
  }

  /**
   * Retrieves the payloads of {@code task} in place. Called once for each task of the run, in
   * order, before its later history pages.
   */
  void retrieveTask(
      PollWorkflowTaskQueueResponse.Builder task, @Nullable StorageOperationMetrics metrics) {
    PollWorkflowTaskQueueResponse original = task.build();
    PollWorkflowTaskQueueResponse retrieved = retrieve(original, metrics);
    if (retrieved != original) {
      task.clear().mergeFrom(retrieved);
    }
  }

  /** Retrieves the payloads of {@code message}, a task or a history page of the run. */
  <T extends Message> T retrieve(T message, @Nullable StorageOperationMetrics metrics) {
    if (runner == null) {
      ExternalStorageRunner.throwIfContainsReference(message);
      return message;
    }
    return runner.retrieve(message, cancellationToken, metrics);
  }
}
