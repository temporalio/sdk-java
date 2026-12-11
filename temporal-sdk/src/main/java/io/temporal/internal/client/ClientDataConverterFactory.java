package io.temporal.internal.client;

import com.google.common.base.Strings;
import io.temporal.common.converter.DataConverter;
import io.temporal.internal.common.converter.TemporalTransferTypeDataConverter;
import io.temporal.internal.payload.storage.ExternalStorageDataConverter;
import io.temporal.internal.payload.storage.ExternalStorageRunner;
import io.temporal.internal.payload.storage.NexusStorageTargets;
import io.temporal.payload.context.NexusSerializationContext;
import io.temporal.payload.context.SerializationContext;
import io.temporal.payload.context.WorkflowSerializationContext;
import io.temporal.payload.storage.StorageDriverTargetInfo;
import io.temporal.payload.storage.StorageDriverWorkflowInfo;
import java.util.Objects;
import javax.annotation.Nullable;

/** Assembles client converters and scopes workflow conversion when workflow identity is known. */
public final class ClientDataConverterFactory {

  private final String namespace;
  private final ExternalStorageDataConverter workflowConverter;

  ClientDataConverterFactory(
      String namespace,
      DataConverter dataConverter,
      @Nullable ExternalStorageRunner externalStorage) {
    this.namespace = namespace;
    // Workflow reads must reject storage references even when no driver is configured.
    this.workflowConverter = withStorage(dataConverter, externalStorage);
  }

  /** Returns a transfer-aware client converter without external storage. */
  public static DataConverter forClient(DataConverter configured) {
    return transferAware(configured);
  }

  /** Returns a client converter with external storage outside transfer conversion. */
  public static DataConverter forClient(
      DataConverter configured, ExternalStorageRunner externalStorage) {
    return withStorage(configured, Objects.requireNonNull(externalStorage, "externalStorage"));
  }

  static ExternalStorageDataConverter withStorage(
      DataConverter configured, @Nullable ExternalStorageRunner externalStorage) {
    return new ExternalStorageDataConverter(transferAware(configured), externalStorage);
  }

  static DataConverter withStorageTarget(
      DataConverter converter, @Nullable StorageDriverTargetInfo storageTarget) {
    return converter instanceof ExternalStorageDataConverter
        ? ((ExternalStorageDataConverter) converter).withStorageTarget(storageTarget)
        : converter;
  }

  public static DataConverter forNexusOperation(
      DataConverter converter, NexusSerializationContext context) {
    return withStorageTarget(converter, NexusStorageTargets.of(context)).withContext(context);
  }

  private static DataConverter transferAware(DataConverter configured) {
    return TemporalTransferTypeDataConverter.wrap(configured);
  }

  DataConverter forWorkflow(
      String workflowId, @Nullable String runId, @Nullable String workflowType) {
    return forWorkflow(
        new WorkflowSerializationContext(namespace, workflowId), workflowId, runId, workflowType);
  }

  /**
   * Same as {@link #forWorkflow(String, String, String)}, but with an explicit serialization
   * context. Used for payloads of a workflow started by a Nexus operation handler, which are
   * serialized with the handler's Nexus context rather than the workflow's own.
   */
  DataConverter forWorkflow(
      SerializationContext context,
      String workflowId,
      @Nullable String runId,
      @Nullable String workflowType) {
    DataConverter converter = workflowConverter.withContext(context);
    return ((ExternalStorageDataConverter) converter)
        .withStorageTarget(
            new StorageDriverWorkflowInfo(
                namespace,
                Strings.emptyToNull(workflowId),
                Strings.emptyToNull(runId),
                Strings.emptyToNull(workflowType)));
  }
}
