package io.temporal.payload.storage;

import com.google.common.annotations.VisibleForTesting;
import com.google.common.base.Preconditions;
import io.temporal.common.Experimental;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import javax.annotation.Nonnull;
import javax.annotation.Nullable;

/**
 * Configuration for offloading large payloads to external storage.
 *
 * <p>The references that replace stored payloads are encoded with the payload codec, like any other
 * payload. A custom {@link io.temporal.common.converter.DataConverter} must implement {@link
 * io.temporal.payload.codec.PayloadCodecProvider} for its codec to apply to references.
 */
@Experimental
public final class ExternalStorage {
  static final int DEFAULT_PAYLOAD_SIZE_THRESHOLD = 256 * 1024;
  static final int DEFAULT_MAX_CONCURRENT_PAYLOAD_VISITS = 3;

  public static Builder newBuilder() {
    return new Builder();
  }

  private final @Nonnull List<StorageDriver> drivers;
  private final @Nonnull StorageDriverSelector driverSelector;
  private final int payloadSizeThreshold;
  private final int maxConcurrentPayloadVisits;
  private final boolean encodeReferences;

  private ExternalStorage(
      @Nonnull List<StorageDriver> drivers,
      @Nonnull StorageDriverSelector driverSelector,
      int payloadSizeThreshold,
      int maxConcurrentPayloadVisits,
      boolean encodeReferences) {
    this.drivers = Collections.unmodifiableList(new ArrayList<>(drivers));
    this.driverSelector = driverSelector;
    this.payloadSizeThreshold = payloadSizeThreshold;
    this.maxConcurrentPayloadVisits = maxConcurrentPayloadVisits;
    this.encodeReferences = encodeReferences;
  }

  @Nonnull
  public List<StorageDriver> getDrivers() {
    return drivers;
  }

  @Nonnull
  public StorageDriverSelector getDriverSelector() {
    return driverSelector;
  }

  /**
   * Minimum payload size in bytes before external storage is considered. {@code 0} stores all
   * payloads. Defaults to 256 KiB.
   */
  public int getPayloadSizeThreshold() {
    return payloadSizeThreshold;
  }

  /**
   * Maximum number of payload lists visited concurrently while offloading or restoring the payloads
   * of a single message. Defaults to 3.
   */
  public int getMaxConcurrentPayloadVisits() {
    return maxConcurrentPayloadVisits;
  }

  /**
   * For internal use only, and may be removed at any time. Whether the references that replace
   * stored payloads are encoded with the payload codec.
   */
  public boolean isEncodeReferences() {
    return encodeReferences;
  }

  public static final class Builder {
    private List<StorageDriver> drivers = Collections.emptyList();
    private StorageDriverSelector driverSelector;
    private int payloadSizeThreshold = ExternalStorage.DEFAULT_PAYLOAD_SIZE_THRESHOLD;
    private int maxConcurrentPayloadVisits = ExternalStorage.DEFAULT_MAX_CONCURRENT_PAYLOAD_VISITS;
    private boolean encodeReferences = true;

    private Builder() {}

    /**
     * At least one driver is required. When more than one is set, a selector is also required. If
     * this is called multiple times, the last one wins and previous drivers are overwritten.
     */
    public Builder setDrivers(@Nonnull List<StorageDriver> drivers) {
      this.drivers = Objects.requireNonNull(drivers, "drivers");
      return this;
    }

    /** Convenience for registering a single driver; no selector is needed in this case. */
    public Builder setDriver(@Nonnull StorageDriver driver) {
      return setDrivers(Collections.singletonList(Objects.requireNonNull(driver, "driver")));
    }

    /** Required when more than one driver is registered; with a single driver it is optional. */
    public Builder setDriverSelector(@Nullable StorageDriverSelector driverSelector) {
      this.driverSelector = driverSelector;
      return this;
    }

    /** Set to {@code 0} to store all payloads. Defaults to 256 KiB. */
    public Builder setPayloadSizeThreshold(int payloadSizeThreshold) {
      this.payloadSizeThreshold = payloadSizeThreshold;
      return this;
    }

    /**
     * Maximum number of payload lists visited concurrently while offloading or restoring the
     * payloads of a single message. Must be at least 1. Defaults to 3.
     */
    public Builder setMaxConcurrentPayloadVisits(int maxConcurrentPayloadVisits) {
      this.maxConcurrentPayloadVisits = maxConcurrentPayloadVisits;
      return this;
    }

    /**
     * For internal use only. Set to {@code false} to write plain, unmarked references, like the
     * ones in histories written before references were encoded.
     */
    @VisibleForTesting
    Builder setEncodeReferences(boolean encodeReferences) {
      this.encodeReferences = encodeReferences;
      return this;
    }

    public ExternalStorage build() {
      Preconditions.checkState(!drivers.isEmpty(), "At least one driver must be provided");
      Preconditions.checkState(
          payloadSizeThreshold >= 0, "payloadSizeThreshold must be greater than or equal to zero");
      Preconditions.checkState(
          maxConcurrentPayloadVisits >= 1, "maxConcurrentPayloadVisits must be at least 1");
      Set<String> names = new HashSet<>();
      for (StorageDriver driver : drivers) {
        String name = driver.getName();
        Preconditions.checkState(
            names.add(name), "Multiple drivers registered with name '%s'", name);
      }
      Preconditions.checkState(
          drivers.size() == 1 || driverSelector != null,
          "driverSelector must be specified when more than one driver is registered");
      StorageDriverSelector selector = driverSelector;
      if (selector == null) {
        StorageDriver driver = drivers.get(0);
        selector = (context, payload) -> driver;
      }
      return new ExternalStorage(
          drivers, selector, payloadSizeThreshold, maxConcurrentPayloadVisits, encodeReferences);
    }
  }
}
