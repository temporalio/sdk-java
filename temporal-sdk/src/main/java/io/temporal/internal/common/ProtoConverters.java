package io.temporal.internal.common;

import io.temporal.api.common.v1.Priority;
import io.temporal.api.enums.v1.VersioningBehavior;
import io.temporal.common.VersioningOverride;
import io.temporal.common.WorkerDeploymentVersion;
import javax.annotation.Nonnull;
import javax.annotation.Nullable;

public class ProtoConverters {
  public static Priority toProto(io.temporal.common.Priority priority) {
    Priority.Builder builder = Priority.newBuilder().setPriorityKey(priority.getPriorityKey());
    if (priority.getFairnessKey() != null) {
      builder.setFairnessKey(priority.getFairnessKey());
    }
    if (priority.getFairnessWeight() != 0.0f) {
      builder.setFairnessWeight(priority.getFairnessWeight());
    }
    return builder.build();
  }

  @Nonnull
  public static io.temporal.common.Priority fromProto(@Nonnull Priority priority) {
    io.temporal.common.Priority.Builder builder =
        io.temporal.common.Priority.newBuilder().setPriorityKey(priority.getPriorityKey());
    if (!priority.getFairnessKey().isEmpty()) {
      builder.setFairnessKey(priority.getFairnessKey());
    }
    if (priority.getFairnessWeight() != 0.0f) {
      builder.setFairnessWeight(priority.getFairnessWeight());
    }
    return builder.build();
  }

  public static io.temporal.api.deployment.v1.WorkerDeploymentVersion toProto(
      WorkerDeploymentVersion v) {
    return io.temporal.api.deployment.v1.WorkerDeploymentVersion.newBuilder()
        .setBuildId(v.getBuildId())
        .setDeploymentName(v.getDeploymentName())
        .build();
  }

  @Nonnull
  public static WorkerDeploymentVersion fromProto(
      @Nonnull io.temporal.api.deployment.v1.WorkerDeploymentVersion v) {
    return new WorkerDeploymentVersion(v.getDeploymentName(), v.getBuildId());
  }

  @Nullable
  @SuppressWarnings("deprecation")
  public static VersioningOverride fromProto(
      @Nonnull io.temporal.api.workflow.v1.VersioningOverride v) {
    if (v.hasPinned()) {
      return new VersioningOverride.PinnedVersioningOverride(fromProto(v.getPinned().getVersion()));
    } else if (v.hasOneTime()) {
      return new VersioningOverride.OneTimeVersioningOverride(
          fromProto(v.getOneTime().getTargetDeploymentVersion()));
    } else if (v.hasAutoUpgrade() && v.getAutoUpgrade()) {
      return new VersioningOverride.AutoUpgradeVersioningOverride();
    } else if (v.getBehavior() == VersioningBehavior.VERSIONING_BEHAVIOR_PINNED
        && !v.getPinnedVersion().isEmpty()) {
      return new VersioningOverride.PinnedVersioningOverride(
          WorkerDeploymentVersion.fromCanonicalString(v.getPinnedVersion()));
    } else if (v.getBehavior() == VersioningBehavior.VERSIONING_BEHAVIOR_AUTO_UPGRADE) {
      return new VersioningOverride.AutoUpgradeVersioningOverride();
    }
    return null;
  }

  @SuppressWarnings("deprecation")
  public static io.temporal.api.workflow.v1.VersioningOverride toProto(VersioningOverride v) {
    if (v instanceof VersioningOverride.PinnedVersioningOverride) {
      VersioningOverride.PinnedVersioningOverride pv =
          (VersioningOverride.PinnedVersioningOverride) v;
      io.temporal.api.workflow.v1.VersioningOverride.PinnedOverride.Builder pinnedBuilder =
          io.temporal.api.workflow.v1.VersioningOverride.PinnedOverride.newBuilder()
              .setVersion(toProto(pv.getVersion()));

      pinnedBuilder.setBehavior(
          io.temporal.api.workflow.v1.VersioningOverride.PinnedOverrideBehavior
              .PINNED_OVERRIDE_BEHAVIOR_PINNED);

      return io.temporal.api.workflow.v1.VersioningOverride.newBuilder()
          .setBehavior(VersioningBehavior.VERSIONING_BEHAVIOR_PINNED)
          .setPinnedVersion(pv.getVersion().toCanonicalString())
          .setPinned(pinnedBuilder.build())
          .build();
    } else if (v instanceof VersioningOverride.OneTimeVersioningOverride) {
      VersioningOverride.OneTimeVersioningOverride oneTime =
          (VersioningOverride.OneTimeVersioningOverride) v;
      return io.temporal.api.workflow.v1.VersioningOverride.newBuilder()
          .setOneTime(
              io.temporal.api.workflow.v1.VersioningOverride.OneTimeOverride.newBuilder()
                  .setTargetDeploymentVersion(toProto(oneTime.getTargetVersion())))
          .build();
    } else {
      return io.temporal.api.workflow.v1.VersioningOverride.newBuilder()
          .setBehavior(VersioningBehavior.VERSIONING_BEHAVIOR_AUTO_UPGRADE)
          .setAutoUpgrade(true)
          .build();
    }
  }

  private ProtoConverters() {}
}
