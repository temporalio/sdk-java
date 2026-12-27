package io.temporal.payload.storage;

public final class ExternalStorageTestUtils {

  /**
   * Writes plain, unmarked references, like the ones in histories written before references were
   * encoded.
   */
  public static ExternalStorage.Builder plainReferences(ExternalStorage.Builder builder) {
    return builder.setEncodeReferences(false);
  }

  private ExternalStorageTestUtils() {}
}
