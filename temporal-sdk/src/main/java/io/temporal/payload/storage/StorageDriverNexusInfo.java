package io.temporal.payload.storage;

import io.temporal.common.Experimental;
import java.util.Objects;
import javax.annotation.Nullable;

/**
 * Identity of the Nexus operation a payload is being stored on behalf of. Provided to a {@link
 * StorageDriver} via {@link StorageDriverStoreContext#getTarget()}. It carries no namespace: the
 * caller and the handler of an operation can be in different namespaces. All fields are best-effort
 * and may be {@code null} when not available at store time; in particular, a handler on a server
 * before 1.30.0 is not told the endpoint.
 */
@Experimental
public final class StorageDriverNexusInfo implements StorageDriverTargetInfo {
  private final @Nullable String endpoint;
  private final @Nullable String service;
  private final @Nullable String operation;

  /**
   * @param endpoint the Nexus endpoint name, or {@code null} if not available
   * @param service the Nexus service name, or {@code null} if not available
   * @param operation the resolved Nexus operation name, or {@code null} if not available
   */
  public StorageDriverNexusInfo(
      @Nullable String endpoint, @Nullable String service, @Nullable String operation) {
    this.endpoint = endpoint;
    this.service = service;
    this.operation = operation;
  }

  @Nullable
  public String getEndpoint() {
    return endpoint;
  }

  @Nullable
  public String getService() {
    return service;
  }

  @Nullable
  public String getOperation() {
    return operation;
  }

  @Override
  public boolean equals(Object o) {
    if (this == o) {
      return true;
    }
    if (!(o instanceof StorageDriverNexusInfo)) {
      return false;
    }
    StorageDriverNexusInfo that = (StorageDriverNexusInfo) o;
    return Objects.equals(endpoint, that.endpoint)
        && Objects.equals(service, that.service)
        && Objects.equals(operation, that.operation);
  }

  @Override
  public int hashCode() {
    return Objects.hash(endpoint, service, operation);
  }
}
