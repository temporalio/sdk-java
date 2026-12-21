package io.temporal.failure;

import io.temporal.common.converter.DataConverter;
import io.temporal.common.converter.EncodedValues;
import io.temporal.common.converter.Values;
import java.util.Objects;
import javax.annotation.Nonnull;
import javax.annotation.Nullable;

/** <b>This exception is expected to be thrown only by the Temporal framework code.</b> */
public final class TerminatedFailure extends TemporalFailure {
  private final Values details;

  public TerminatedFailure(String message, @Nullable Throwable cause) {
    this(message, new EncodedValues(), cause);
  }

  public TerminatedFailure(String message, @Nonnull Values details, @Nullable Throwable cause) {
    super(message, message, cause);
    this.details = Objects.requireNonNull(details);
  }

  /**
   * Details passed to {@link io.temporal.client.WorkflowStub#terminate(String, Object...)}.
   *
   * <p>Empty when the workflow was terminated without details. The values are decoded with the
   * workflow data converter, including a payload codec and external payload storage.
   */
  public Values getDetails() {
    return details;
  }

  @Override
  public void setDataConverter(DataConverter converter) {
    ((EncodedValues) details).setDataConverter(converter);
  }
}
