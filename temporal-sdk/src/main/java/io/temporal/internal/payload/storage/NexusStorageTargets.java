package io.temporal.internal.payload.storage;

import com.google.common.base.Strings;
import io.temporal.payload.context.NexusSerializationContext;
import io.temporal.payload.storage.StorageDriverNexusInfo;
import javax.annotation.Nullable;

public final class NexusStorageTargets {

  public static StorageDriverNexusInfo of(NexusSerializationContext context) {
    return of(context.getEndpoint(), context.getService(), context.getOperation());
  }

  // A handler on a server before 1.30.0 is not told the endpoint, so there it is empty.
  public static StorageDriverNexusInfo of(
      @Nullable String endpoint, @Nullable String service, @Nullable String operation) {
    return new StorageDriverNexusInfo(
        Strings.emptyToNull(endpoint),
        Strings.emptyToNull(service),
        Strings.emptyToNull(operation));
  }

  private NexusStorageTargets() {}
}
