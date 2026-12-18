package io.temporal.payload.storage.s3driver;

import io.temporal.payload.storage.StorageDriverActivityInfo;
import io.temporal.payload.storage.StorageDriverNexusInfo;
import io.temporal.payload.storage.StorageDriverTargetInfo;
import io.temporal.payload.storage.StorageDriverWorkflowInfo;
import java.nio.charset.StandardCharsets;
import javax.annotation.Nullable;

/**
 * Builds the content-addressable S3 object key. The key format and percent-encoding rules are the
 * cross-SDK specification documented in this package's {@code README.md}.
 */
final class S3StorageKey {
  private static final String KEY_VERSION = "v0";
  private static final int MAX_KEY_BYTES = 1024;

  // Percent-encode every key byte except letters, digits, and these. This is Python's
  // quote(safe="") scheme restricted to characters AWS documents as always-safe in S3 object keys.
  // Notably '~' is excluded (AWS lists it under "characters to avoid"), so it is escaped here even
  // though Python leaves it literal.
  private static final String SAFE_PUNCTUATION = "-_.";

  private S3StorageKey() {}

  static String forPayload(
      @Nullable StorageDriverTargetInfo target,
      @Nullable String namespace,
      String hashAlgorithm,
      String hexDigest) {
    String digestSegment = "/d/" + hashAlgorithm + "/" + hexDigest;
    String prefix = KEY_VERSION + "/ns/" + escapePathSegment(namespace);
    String contextSegments = "";
    if (target instanceof StorageDriverWorkflowInfo) {
      StorageDriverWorkflowInfo wf = (StorageDriverWorkflowInfo) target;
      prefix = KEY_VERSION + "/ns/" + escapePathSegment(wf.getNamespace());
      contextSegments =
          "/wt/"
              + escapePathSegment(wf.getType())
              + "/wi/"
              + escapePathSegment(wf.getId())
              + "/ri/"
              + escapePathSegment(wf.getRunId());
    } else if (target instanceof StorageDriverActivityInfo) {
      StorageDriverActivityInfo act = (StorageDriverActivityInfo) target;
      prefix = KEY_VERSION + "/ns/" + escapePathSegment(act.getNamespace());
      contextSegments =
          "/at/"
              + escapePathSegment(act.getType())
              + "/ai/"
              + escapePathSegment(act.getId())
              + "/ri/"
              + escapePathSegment(act.getRunId());
    } else if (target instanceof StorageDriverNexusInfo) {
      StorageDriverNexusInfo nexus = (StorageDriverNexusInfo) target;
      // Without an endpoint there is no authorization scope to key by.
      if (nexus.getEndpoint() != null && !nexus.getEndpoint().isEmpty()) {
        prefix = KEY_VERSION + "/ep/" + escapePathSegment(nexus.getEndpoint());
        contextSegments =
            "/sv/"
                + escapePathSegment(nexus.getService())
                + "/op/"
                + escapePathSegment(nexus.getOperation());
      }
    }
    String key = prefix + contextSegments + digestSegment;
    if (key.getBytes(StandardCharsets.UTF_8).length <= MAX_KEY_BYTES) {
      return key;
    }
    // Keep the namespace or endpoint scope for authorization policies. A key that is still too
    // long is left for S3 to reject.
    return prefix + digestSegment;
  }

  static String escapePathSegment(@Nullable String value) {
    if (value == null || value.isEmpty()) {
      return "null";
    }
    StringBuilder sb = new StringBuilder(value.length());
    for (byte b : value.getBytes(StandardCharsets.UTF_8)) {
      int c = b & 0xFF;
      if ((c >= 'A' && c <= 'Z')
          || (c >= 'a' && c <= 'z')
          || (c >= '0' && c <= '9')
          || SAFE_PUNCTUATION.indexOf(c) >= 0) {
        sb.append((char) c);
      } else {
        sb.append('%');
        sb.append(Character.toUpperCase(Character.forDigit((c >> 4) & 0xF, 16)));
        sb.append(Character.toUpperCase(Character.forDigit(c & 0xF, 16)));
      }
    }
    return sb.toString();
  }
}
