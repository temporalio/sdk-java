package io.temporal.payload.storage.azureblobdriver;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/** SHA-256 hashing for the Azure Blob Storage driver. */
final class PayloadHasher {
  private static final char[] HEX = "0123456789abcdef".toCharArray();

  private PayloadHasher() {}

  /** Returns the lower-case SHA-256 hex digest of {@code data}. */
  static String sha256Hex(byte[] data) {
    byte[] digest;
    try {
      digest = MessageDigest.getInstance("SHA-256").digest(data);
    } catch (NoSuchAlgorithmException e) {
      throw new AssertionError("SHA-256 MessageDigest cannot be found", e);
    }
    StringBuilder sb = new StringBuilder(digest.length * 2);
    for (byte b : digest) {
      sb.append(HEX[(b >> 4) & 0xF]).append(HEX[b & 0xF]);
    }
    return sb.toString();
  }
}
