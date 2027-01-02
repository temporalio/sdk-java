package io.temporal.internal.payload.storage;

import com.google.common.base.Throwables;
import com.google.protobuf.Message;
import com.uber.m3.tally.Scope;
import io.temporal.api.common.v1.Payload;
import io.temporal.api.sdk.v1.ExternalStorageReference;
import io.temporal.common.CancellationToken;
import io.temporal.internal.common.AsyncSemaphore;
import io.temporal.internal.payload.visitor.MessageVisitor;
import io.temporal.internal.payload.visitor.PayloadVisitorOptions;
import io.temporal.internal.payload.visitor.PayloadVisitors;
import io.temporal.payload.storage.ExternalStorage;
import io.temporal.payload.storage.PayloadCache;
import io.temporal.payload.storage.StorageDriver;
import io.temporal.payload.storage.StorageDriverTargetInfo;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import javax.annotation.Nullable;

/**
 * External storage offloads large payloads via {@link StorageDriver}s. It walks messages using
 * {@link PayloadVisitors} transforming payloads to and from {@link ExternalStorageReference} using
 * {@link ExternalStoragePayloadTransformer}. Use {@link ExternalStorage} via {@link #create} to
 * configure external storage.
 *
 * <p>The runner only handles plain references. {@link ExternalStorageOperations} adds the payload
 * codec passes over references.
 */
public final class ExternalStorageRunner {
  private final ExternalStoragePayloadTransformer payloadTransformer;
  private final int maxOperationsPerMessage;
  private final boolean encodeReferences;

  /** Limits the operations of the client or worker that owns this runner. */
  private final AsyncSemaphore driverOperationSemaphore;

  /**
   * Returns a runner with its own MaxDriverOperations limit.
   *
   * @param namespace namespace of the client or worker that will use this runner, exposed to
   *     drivers and selectors on store and included in every payload cache key.
   * @param payloadCache cache for stored and retrieved payloads, or {@link PayloadCache#disabled()}
   *     to turn caching off.
   * @param metricsScope scope that records the payload cache metrics.
   */
  public static ExternalStorageRunner create(
      ExternalStorage options, String namespace, PayloadCache payloadCache, Scope metricsScope) {
    return new ExternalStorageRunner(
        ExternalStoragePayloadTransformer.fromOptions(
            options, namespace, payloadCache, metricsScope),
        options.getConcurrency().getMaxOperationsPerMessage(),
        new AsyncSemaphore(options.getConcurrency().getMaxDriverOperations()),
        options.isEncodeReferences());
  }

  ExternalStorageRunner(
      ExternalStoragePayloadTransformer payloadTransformer,
      int maxOperationsPerMessage,
      AsyncSemaphore driverOperationSemaphore,
      boolean encodeReferences) {
    this.payloadTransformer = payloadTransformer;
    this.maxOperationsPerMessage = maxOperationsPerMessage;
    this.driverOperationSemaphore = driverOperationSemaphore;
    this.encodeReferences = encodeReferences;
  }

  /** Returns limits scoped to a single message. */
  private MessageStorageLimits newMessageLimits() {
    return new MessageStorageLimits(maxOperationsPerMessage, driverOperationSemaphore);
  }

  /** Whether the references that replace stored payloads are encoded with the payload codec. */
  boolean isEncodeReferences() {
    return encodeReferences;
  }

  /** Stores the payloads of {@code builder}, leaving the references that replace them plain. */
  public void store(
      Message.Builder builder,
      @Nullable StorageDriverTargetInfo target,
      @Nullable MessageVisitor<StorageDriverTargetInfo> targetVisitor,
      CancellationToken<CancellationException> cancellationToken) {
    store(builder, target, targetVisitor, cancellationToken, null);
  }

  public void store(
      Message.Builder builder,
      @Nullable StorageDriverTargetInfo target,
      @Nullable MessageVisitor<StorageDriverTargetInfo> targetVisitor,
      CancellationToken<CancellationException> cancellationToken,
      @Nullable StorageOperationMetrics metrics) {
    getOrThrowIfCancelled(
        storeAsync(builder, target, targetVisitor, cancellationToken, metrics), cancellationToken);
  }

  public CompletableFuture<Void> storeAsync(
      Message.Builder builder,
      @Nullable StorageDriverTargetInfo target,
      @Nullable MessageVisitor<StorageDriverTargetInfo> targetVisitor,
      CancellationToken<CancellationException> cancellationToken) {
    return storeAsync(builder, target, targetVisitor, cancellationToken, null);
  }

  public CompletableFuture<Void> storeAsync(
      Message.Builder builder,
      @Nullable StorageDriverTargetInfo target,
      @Nullable MessageVisitor<StorageDriverTargetInfo> targetVisitor,
      CancellationToken<CancellationException> cancellationToken,
      @Nullable StorageOperationMetrics metrics) {
    return PayloadVisitors.visit(
        builder,
        storeOptions(target, targetVisitor, cancellationToken, newMessageLimits(), metrics));
  }

  /**
   * Retrieves the plain references in {@code message}, leaving any reference encoded with the
   * payload codec in place.
   */
  public <T extends Message> T retrieve(
      T message, CancellationToken<CancellationException> cancellationToken) {
    return retrieve(message, cancellationToken, null);
  }

  public <T extends Message> T retrieve(
      T message,
      CancellationToken<CancellationException> cancellationToken,
      @Nullable StorageOperationMetrics metrics) {
    return getOrThrowIfCancelled(
        retrieveAsync(message, cancellationToken, metrics), cancellationToken);
  }

  public <T extends Message> CompletableFuture<T> retrieveAsync(
      T message,
      CancellationToken<CancellationException> cancellationToken,
      @Nullable StorageOperationMetrics metrics) {
    return PayloadVisitors.visit(
        message, retrieveOptions(cancellationToken, newMessageLimits(), metrics));
  }

  /**
   * Throws {@link ExternalStorageNotConfiguredException} if {@code message} contains any reference
   * payload, encoded or not. Used at inbound task boundaries when external storage is not
   * configured.
   */
  public static void throwIfContainsReference(Message message) {
    PayloadVisitorOptions<Void> options =
        PayloadVisitorOptions.<Void>newBuilder(
                (context, payloads) -> {
                  for (Payload payload : payloads) {
                    if (ExternalStorageReferences.isAnyReference(payload)) {
                      throw new ExternalStorageNotConfiguredException();
                    }
                  }
                  return CompletableFuture.completedFuture(payloads);
                })
            .setSkipSearchAttributes(true)
            .build();
    join(PayloadVisitors.visit(message.toBuilder(), options));
  }

  static void join(CompletableFuture<?> future) {
    try {
      future.join();
    } catch (CompletionException e) {
      Throwable cause = e.getCause() != null ? e.getCause() : e;
      Throwables.throwIfUnchecked(cause);
      throw e;
    }
  }

  static <T> T getOrThrowIfCancelled(
      CompletableFuture<T> future, CancellationToken<CancellationException> cancellationToken) {
    CompletableFuture<Void> cancellation = cancellationToken.getCancellationFuture();
    try {
      CompletableFuture.anyOf(future, cancellation).get();
      return future.get();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      CancellationException cancelled =
          new CancellationException("External storage operation interrupted");
      cancelled.initCause(e);
      throw cancelled;
    } catch (ExecutionException e) {
      Throwable cause = e.getCause() != null ? e.getCause() : e;
      Throwables.throwIfUnchecked(cause);
      throw new CompletionException(cause);
    } finally {
      cancellation.complete(null);
    }
  }

  private PayloadVisitorOptions<StorageDriverTargetInfo> storeOptions(
      @Nullable StorageDriverTargetInfo target,
      @Nullable MessageVisitor<StorageDriverTargetInfo> targetVisitor,
      CancellationToken<CancellationException> cancellationToken,
      MessageStorageLimits limits,
      @Nullable StorageOperationMetrics metrics) {
    return PayloadVisitorOptions.<StorageDriverTargetInfo>newBuilder(
            (visitedTarget, payloads) ->
                payloadTransformer.store(
                    payloads, visitedTarget, cancellationToken, limits, metrics))
        .setInitialContext(target)
        .setMessageVisitor(targetVisitor)
        .setConcurrency(limits.maxOperationsPerMessage())
        .setSkipSearchAttributes(true)
        .build();
  }

  private PayloadVisitorOptions<Void> retrieveOptions(
      CancellationToken<CancellationException> cancellationToken,
      MessageStorageLimits limits,
      @Nullable StorageOperationMetrics metrics) {
    return PayloadVisitorOptions.<Void>newBuilder(
            (context, payloads) ->
                payloadTransformer.retrieve(payloads, cancellationToken, limits, metrics))
        .setConcurrency(limits.maxOperationsPerMessage())
        .setSkipSearchAttributes(true)
        .build();
  }
}
