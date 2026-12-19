package io.temporal.internal.common;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

public class InternalUtilsTest {

  @Test
  public void nameUuidV5MatchesRfc4122() {
    // Expected value computed with Go's uuid.NewSHA1(uuid.Nil, []byte("abc:start")), which derives
    // the same start request ID.
    assertEquals("b31257d7-1132-5e9d-b4fa-403643de78db", InternalUtils.nameUuidV5("abc:start"));
  }
}
