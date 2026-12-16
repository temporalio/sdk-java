package io.temporal.worker.tuning;

import static org.junit.Assert.*;

import com.uber.m3.tally.NoopScope;
import io.temporal.internal.worker.SlotReservationData;
import io.temporal.internal.worker.TrackingSlotSupplier;
import java.util.Collections;
import java.util.Map;
import org.junit.Test;

public class FixedSizeSlotSupplierTest {

  @Test
  public void ensureInterruptingReservationWorksWhenWaitingOnSemaphoreInQueue() throws Exception {
    FixedSizeSlotSupplier<WorkflowSlotInfo> supplier = new FixedSizeSlotSupplier<>(1);
    TrackingSlotSupplier<WorkflowSlotInfo> trackingSS =
        new TrackingSlotSupplier<>(supplier, new NoopScope());
    // Reserve one slot and don't release
    SlotPermit firstPermit =
        trackingSS.reserveSlot(new SlotReservationData("bla", "blah", "bla")).get();

    // Try to reserve another slot
    SlotSupplierFuture secondSlotFuture =
        trackingSS.reserveSlot(new SlotReservationData("bla", "blah", "bla"));
    // Try to reserve a third
    SlotSupplierFuture thirdSlotFuture =
        trackingSS.reserveSlot(new SlotReservationData("bla", "blah", "bla"));

    // Cancel second reservation & release first permit, which should allow third to be acquired
    SlotPermit maybePermit = secondSlotFuture.abortReservation();
    assertNull(maybePermit);
    trackingSS.releaseSlot(SlotReleaseReason.neverUsed(), firstPermit);

    SlotPermit p = thirdSlotFuture.get();
    assertNotNull(p);
  }

  /**
   * When {@code abortReservation} wins the race against a semaphore grant that already completed
   * but has not yet propagated to the wrapper, the abort handler's {@code cancel} fails. The
   * supplier must then return the acquired semaphore permit itself, or capacity leaks permanently.
   * The race window is inside {@code CompletableFuture} propagation, so this hammers it and asserts
   * the semaphore is fully recovered after every iteration.
   */
  @Test
  public void abortRacingWithSemaphoreGrantDoesNotLeakPermit() throws Exception {
    SlotReserveContext<WorkflowSlotInfo> ctx = reserveContext();
    for (int i = 0; i < 300; i++) {
      FixedSizeSlotSupplier<WorkflowSlotInfo> supplier = new FixedSizeSlotSupplier<>(1);
      SlotPermit held = supplier.tryReserveSlot(ctx).get();
      assertNotNull(held);
      SlotSupplierFuture pending = supplier.reserveSlot(ctx);

      Thread releaser =
          new Thread(
              () -> {
                try {
                  supplier.releaseSlot(releaseContext(held));
                } catch (Exception e) {
                  throw new RuntimeException(e);
                }
              });
      releaser.start();
      SlotPermit abortedPermit = pending.abortReservation();
      releaser.join();
      if (abortedPermit != null) {
        // The reservation was granted before the abort; return its permit like the slot queue
        // would, so the semaphore accounting stays balanced.
        supplier.releaseSlot(releaseContext(abortedPermit));
      }

      // Whatever the interleaving, exactly one permit must remain acquirable: the released one,
      // either delivered to the pending reservation or refunded by the abort handler.
      SlotPermit recovered = supplier.tryReserveSlot(ctx).orElse(null);
      assertNotNull(
          "semaphore permit leaked on iteration " + i + " — abort raced with grant", recovered);
    }
  }

  private static SlotReserveContext<WorkflowSlotInfo> reserveContext() {
    return new SlotReserveContext<WorkflowSlotInfo>() {
      @Override
      public String getTaskQueue() {
        return "bla";
      }

      @Override
      public Map<SlotPermit, WorkflowSlotInfo> getUsedSlots() {
        return Collections.emptyMap();
      }

      @Override
      public String getWorkerIdentity() {
        return "blah";
      }

      @Override
      public String getWorkerBuildId() {
        return "bla";
      }

      @Override
      public int getNumIssuedSlots() {
        return 0;
      }
    };
  }

  private static SlotReleaseContext<WorkflowSlotInfo> releaseContext(SlotPermit permit) {
    return new SlotReleaseContext<WorkflowSlotInfo>() {
      @Override
      public SlotReleaseReason getSlotReleaseReason() {
        return SlotReleaseReason.taskComplete();
      }

      @Override
      public SlotPermit getSlotPermit() {
        return permit;
      }

      @Override
      public WorkflowSlotInfo getSlotInfo() {
        return null;
      }
    };
  }
}
