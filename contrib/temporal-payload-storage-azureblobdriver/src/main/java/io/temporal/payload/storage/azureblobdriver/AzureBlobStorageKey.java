package io.temporal.payload.storage.azureblobdriver;

import io.temporal.payload.storage.StorageDriverActivityInfo;
import io.temporal.payload.storage.StorageDriverTargetInfo;
import io.temporal.payload.storage.StorageDriverWorkflowInfo;
import java.nio.charset.StandardCharsets;
import javax.annotation.Nullable;

/**
 * Builds versioned blob names. Matches the Python Azure Blob Storage driver, so both SDKs address
 * identical payloads with identical names.
 */
final class AzureBlobStorageKey {
  private static final int MAX_NAME_BYTES = 1024;
  private static final String UNSAFE_CHARACTERS = "/\\%";
  private static final char[] HEX = "0123456789ABCDEF".toCharArray();

  private AzureBlobStorageKey() {}

  /**
   * Returns the blob name for a payload. Uses {@code namespace} only when {@code target} is absent.
   * Names over 1,024 UTF-8 bytes fall back to the namespace and digest, retaining the namespace for
   * access policies on name prefixes.
   */
  static String forPayload(
      @Nullable StorageDriverTargetInfo target, @Nullable String namespace, String hexDigest) {
    String digest = "/d/sha256/" + hexDigest;
    String context = "";
    if (target instanceof StorageDriverWorkflowInfo) {
      StorageDriverWorkflowInfo workflow = (StorageDriverWorkflowInfo) target;
      namespace = workflow.getNamespace();
      context =
          "/wt/"
              + escapePathSegment(workflow.getType())
              + "/wi/"
              + escapePathSegment(workflow.getId())
              + "/ri/"
              + escapePathSegment(workflow.getRunId());
    } else if (target instanceof StorageDriverActivityInfo) {
      StorageDriverActivityInfo activity = (StorageDriverActivityInfo) target;
      namespace = activity.getNamespace();
      context =
          "/at/"
              + escapePathSegment(activity.getType())
              + "/ai/"
              + escapePathSegment(activity.getId())
              + "/ri/"
              + escapePathSegment(activity.getRunId());
    }
    String prefix = "v0/ns/" + escapePathSegment(namespace);
    String name = prefix + context + digest;
    if (name.getBytes(StandardCharsets.UTF_8).length > MAX_NAME_BYTES) {
      return prefix + digest;
    }
    return name;
  }

  /**
   * Percent-encodes one path segment, preserving readable Unicode. Encodes forward slash and
   * backslash (which would add path segments), percent (keeping the encoding injective), the
   * control characters and code points that Azure rejects or recommends against in blob names, and
   * a trailing dot, since Azure path segments should not end with one. Empty or missing values
   * become {@code "null"}.
   *
   * @see <a
   *     href="https://learn.microsoft.com/rest/api/storageservices/naming-and-referencing-containers--blobs--and-metadata">Naming
   *     and referencing containers, blobs, and metadata</a>
   */
  static String escapePathSegment(@Nullable String value) {
    if (value == null || value.isEmpty()) {
      return "null";
    }
    StringBuilder encoded = new StringBuilder(value.length());
    for (int i = 0; i < value.length(); ) {
      int codePoint = value.codePointAt(i);
      i += Character.charCount(codePoint);
      if (isUnsafe(codePoint)) {
        appendPercentEncoded(encoded, codePoint);
      } else {
        encoded.appendCodePoint(codePoint);
      }
    }
    int last = encoded.length() - 1;
    if (encoded.charAt(last) == '.') {
      encoded.setLength(last);
      encoded.append("%2E");
    }
    return encoded.toString();
  }

  private static boolean isUnsafe(int codePoint) {
    return UNSAFE_CHARACTERS.indexOf(codePoint) >= 0
        || codePoint <= 0x1F // C0 control characters
        || (codePoint >= 0x7F && codePoint <= 0x9F) // DEL and C1 control characters
        || (codePoint >= 0xD800 && codePoint <= 0xDFFF) // Unpaired surrogates
        || (codePoint >= 0xE000 && codePoint <= 0xF8FF) // Private use area
        || (codePoint >= 0xFDD0 && codePoint <= 0xFDEF) // Noncharacters
        || (codePoint >= 0xFFF0 && codePoint <= 0xFFFF) // Specials, including U+FFFE and U+FFFF
        || (codePoint & 0xFFFE) == 0xFFFE // U+xFFFE and U+xFFFF on every plane
        || codePoint >= 0xF0000; // Supplementary private use areas
  }

  /**
   * Appends each UTF-8 byte of the code point as {@code %XX}. Unpaired surrogates use their
   * generalized UTF-8 form, matching Python's {@code surrogatepass} error handler.
   */
  private static void appendPercentEncoded(StringBuilder out, int codePoint) {
    if (codePoint < 0x80) {
      appendByte(out, codePoint);
    } else if (codePoint < 0x800) {
      appendByte(out, 0xC0 | (codePoint >> 6));
      appendByte(out, 0x80 | (codePoint & 0x3F));
    } else if (codePoint < 0x10000) {
      appendByte(out, 0xE0 | (codePoint >> 12));
      appendByte(out, 0x80 | ((codePoint >> 6) & 0x3F));
      appendByte(out, 0x80 | (codePoint & 0x3F));
    } else {
      appendByte(out, 0xF0 | (codePoint >> 18));
      appendByte(out, 0x80 | ((codePoint >> 12) & 0x3F));
      appendByte(out, 0x80 | ((codePoint >> 6) & 0x3F));
      appendByte(out, 0x80 | (codePoint & 0x3F));
    }
  }

  private static void appendByte(StringBuilder out, int value) {
    out.append('%').append(HEX[(value >> 4) & 0xF]).append(HEX[value & 0xF]);
  }
}
