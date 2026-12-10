package io.temporal.payload.storage.azureblobdriver;

import static org.junit.Assert.assertEquals;

import io.temporal.payload.storage.StorageDriverActivityInfo;
import io.temporal.payload.storage.StorageDriverTargetInfo;
import io.temporal.payload.storage.StorageDriverWorkflowInfo;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import org.junit.Test;

public class AzureBlobStorageKeyTest {
  private static final String DIGEST =
      "9f86d081884c7d659a2feaa0c55ad015a3bf4f1b2b0b822cd15d6c15b0f00a08";

  /** The same examples as the Python driver's tests, so both SDKs produce identical names. */
  @Test
  public void segmentEncodingMatchesPythonDriver() {
    String[][] examples = {
      {null, "null"},
      {"", "null"},
      {"hello-world_v2.0", "hello-world_v2.0"},
      {"日本語 café 😀", "日本語 café 😀"},
      {"a+b=c@d!$&'();,#[]*?:\"<>|", "a+b=c@d!$&'();,#[]*?:\"<>|"},
      {"/\\%", "%2F%5C%25"},
      {"\u0000\n\r\u001f\u007f\u0080\u009f", "%00%0A%0D%1F%7F%C2%80%C2%9F"},
      {"", "%EE%80%80%EF%A3%BF"},
      {"﷐﷯", "%EF%B7%90%EF%B7%AF"},
      {"￰�￾￿", "%EF%BF%B0%EF%BF%BD%EF%BF%BE%EF%BF%BF"},
      {
        new String(Character.toChars(0x1FFFE)) + new String(Character.toChars(0x10FFFF)),
        "%F0%9F%BF%BE%F4%8F%BF%BF"
      },
      {new String(Character.toChars(0xF0000)), "%F3%B0%80%80"},
      {"\ud800", "%ED%A0%80"},
      {"\udc00x", "%ED%B0%80x"},
      {".", "%2E"},
      {"..", ".%2E"},
      {"a.", "a%2E"},
      {"a..", "a.%2E"},
      {".a", ".a"},
      {"a.b", "a.b"},
      {"a/b", "a%2Fb"},
      {"a%2Fb", "a%252Fb"},
    };
    for (String[] example : examples) {
      assertEquals(
          String.valueOf(example[0]),
          example[1],
          AzureBlobStorageKey.escapePathSegment(example[0]));
    }
  }

  @Test
  public void workflowActivityAndNamespaceOnlyNames() {
    assertEquals(
        "v0/ns/my namespace/wt/my%2Fworkflow/wi/wf id+1/ri/run=abc/d/sha256/" + DIGEST,
        AzureBlobStorageKey.forPayload(
            new StorageDriverWorkflowInfo("my namespace", "wf id+1", "run=abc", "my/workflow"),
            "ignored",
            DIGEST));
    assertEquals(
        "v0/ns/default/at/MyActivity/ai/act-789/ri/run-abc/d/sha256/" + DIGEST,
        AzureBlobStorageKey.forPayload(
            new StorageDriverActivityInfo("default", "act-789", "run-abc", "MyActivity"),
            null,
            DIGEST));
    assertEquals(
        "v0/ns/ambient/d/sha256/" + DIGEST,
        AzureBlobStorageKey.forPayload(null, "ambient", DIGEST));
    assertEquals(
        "v0/ns/null/d/sha256/" + DIGEST, AzureBlobStorageKey.forPayload(null, null, DIGEST));
    assertEquals(
        "v0/ns/ambient/d/sha256/" + DIGEST,
        AzureBlobStorageKey.forPayload(new StorageDriverTargetInfo() {}, "ambient", DIGEST));
  }

  @Test
  public void missingIdentityFieldsUseNullSegments() {
    assertEquals(
        "v0/ns/null/wt/null/wi/null/ri/null/d/sha256/" + DIGEST,
        AzureBlobStorageKey.forPayload(
            new StorageDriverWorkflowInfo("", null, "", null), "ambient", DIGEST));
  }

  @Test
  public void namesOverLimitFallBackToNamespaceAndDigest() {
    for (boolean workflow : new boolean[] {true, false}) {
      for (String character : new String[] {"x", "日"}) {
        for (int size : new int[] {1023, 1024, 1025}) {
          String prefix = workflow ? "v0/ns/ns/wt/Type/wi/" : "v0/ns/ns/at/Type/ai/";
          String suffix = "/ri/run/d/sha256/" + DIGEST;
          int remaining = size - prefix.length() - suffix.length();
          int width = character.getBytes(StandardCharsets.UTF_8).length;
          String id =
              String.join("", Collections.nCopies(remaining / width, character))
                  + String.join("", Collections.nCopies(remaining % width, "x"));
          StorageDriverTargetInfo target =
              workflow
                  ? new StorageDriverWorkflowInfo("ns", id, "run", "Type")
                  : new StorageDriverActivityInfo("ns", id, "run", "Type");
          String expected = size > 1024 ? "v0/ns/ns/d/sha256/" + DIGEST : prefix + id + suffix;
          assertEquals(
              workflow + " " + character + " " + size,
              expected,
              AzureBlobStorageKey.forPayload(target, null, DIGEST));
        }
      }
    }
  }

  @Test
  public void longNamespaceIsKeptEvenWhenOverLimit() {
    String namespace = String.join("", Collections.nCopies(400, "日"));
    assertEquals(
        "v0/ns/" + namespace + "/d/sha256/" + DIGEST,
        AzureBlobStorageKey.forPayload(null, namespace, DIGEST));
  }
}
