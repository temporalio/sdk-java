package io.temporal.payload.storage.azureblobdriver;

import io.temporal.api.common.v1.Payload;
import io.temporal.common.Experimental;
import io.temporal.payload.storage.StorageDriverStoreContext;
import javax.annotation.Nonnull;

/**
 * Resolves the target blob container for a payload. Use {@link
 * AzureBlobStorageDriver.Builder#setContainer(String)} for a fixed container, or supply a resolver
 * via {@link AzureBlobStorageDriver.Builder#setContainerResolver(ContainerResolver)} to choose a
 * container per payload.
 */
@Experimental
@FunctionalInterface
public interface ContainerResolver {
  @Nonnull
  String resolveContainer(@Nonnull StorageDriverStoreContext context, @Nonnull Payload payload);
}
