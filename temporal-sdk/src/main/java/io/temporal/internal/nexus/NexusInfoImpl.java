package io.temporal.internal.nexus;

import io.temporal.nexus.NexusOperationInfo;
import javax.annotation.Nullable;

class NexusInfoImpl implements NexusOperationInfo {
  private final String namespace;
  private final String taskQueue;
  private final String endpoint;
  private final String service;
  private final String operation;
  private final @Nullable String requestId;

  NexusInfoImpl(
      String namespace,
      String taskQueue,
      String endpoint,
      String service,
      String operation,
      @Nullable String requestId) {
    this.namespace = namespace;
    this.taskQueue = taskQueue;
    this.endpoint = endpoint;
    this.service = service;
    this.operation = operation;
    this.requestId = requestId;
  }

  @Override
  public String getNamespace() {
    return namespace;
  }

  @Override
  public String getTaskQueue() {
    return taskQueue;
  }

  @Override
  public String getEndpoint() {
    return endpoint;
  }

  @Override
  public String getService() {
    return service;
  }

  @Override
  public String getOperation() {
    return operation;
  }

  @Override
  public @Nullable String getRequestId() {
    return requestId;
  }
}
