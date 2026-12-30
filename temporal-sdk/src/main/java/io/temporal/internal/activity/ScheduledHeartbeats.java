package io.temporal.internal.activity;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The heartbeat contexts of one worker that have a heartbeat scheduled on the worker's heartbeat
 * executor, so that the worker can send the heartbeats held back by throttling when it shuts down.
 */
final class ScheduledHeartbeats {
  private final Set<HeartbeatContextImpl> contexts = ConcurrentHashMap.newKeySet();
  private volatile boolean shuttingDown;

  /**
   * Adds a context that schedules a heartbeat. Returns false once the shutdown started, when
   * heartbeats are not scheduled anymore.
   */
  synchronized boolean add(HeartbeatContextImpl context) {
    if (shuttingDown) {
      return false;
    }
    contexts.add(context);
    return true;
  }

  void remove(HeartbeatContextImpl context) {
    contexts.remove(context);
  }

  boolean isShuttingDown() {
    return shuttingDown;
  }

  /** Starts the shutdown and returns the contexts that have a heartbeat scheduled. */
  synchronized List<HeartbeatContextImpl> startShutdown() {
    shuttingDown = true;
    return new ArrayList<>(contexts);
  }
}
