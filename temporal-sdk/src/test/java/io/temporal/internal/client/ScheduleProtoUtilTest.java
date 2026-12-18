package io.temporal.internal.client;

import io.temporal.api.enums.v1.VersioningBehavior;
import io.temporal.api.schedule.v1.ScheduleAction;
import io.temporal.client.WorkflowOptions;
import io.temporal.client.schedules.ScheduleActionStartWorkflow;
import io.temporal.client.schedules.ScheduleClientOptions;
import io.temporal.client.schedules.SchedulePolicy;
import io.temporal.common.VersioningOverride;
import io.temporal.common.WorkerDeploymentVersion;
import io.temporal.common.converter.CodecDataConverter;
import io.temporal.common.converter.CodecDataConverterTest.PrefixPayloadCodec;
import io.temporal.common.converter.DataConverter;
import io.temporal.common.converter.DefaultDataConverter;
import io.temporal.common.converter.TransferTypeTestModel;
import io.temporal.common.interceptors.Header;
import java.time.Duration;
import java.util.Collections;
import org.junit.Assert;
import org.junit.Test;

public class ScheduleProtoUtilTest {
  private final ScheduleProtoUtil util =
      new ScheduleProtoUtil(null, "test-namespace", Collections.emptyList(), null);

  @Test
  public void actionMetadataNeitherField() {
    assertActionMetadataRoundTrip(null, null);
  }

  @Test
  public void actionMetadataSummaryOnly() {
    assertActionMetadataRoundTrip("s", null);
  }

  @Test
  public void actionMetadataDetailsOnly() {
    assertActionMetadataRoundTrip(null, "d");
  }

  @Test
  public void actionMetadataBothFields() {
    assertActionMetadataRoundTrip("s", "d");
  }

  @Test
  public void actionMetadataEmptySummary() {
    assertActionMetadataRoundTrip("", null);
  }

  @Test
  public void actionMetadataEmptyDetails() {
    assertActionMetadataRoundTrip(null, "");
  }

  private void assertActionMetadataRoundTrip(String summary, String details) {
    ScheduleProtoUtil util =
        new ScheduleProtoUtil(
            null,
            "test-namespace",
            Collections.emptyList(),
            DefaultDataConverter.STANDARD_INSTANCE);
    ScheduleActionStartWorkflow action =
        ScheduleActionStartWorkflow.newBuilder()
            .setWorkflowType("workflow")
            .setOptions(
                WorkflowOptions.newBuilder()
                    .setWorkflowId("id")
                    .setTaskQueue("q")
                    .setStaticSummary(summary)
                    .setStaticDetails(details)
                    .build())
            .build();
    ScheduleAction proto = util.actionToProto(action, null);
    Assert.assertEquals(
        summary != null || details != null, proto.getStartWorkflow().hasUserMetadata());
    Assert.assertEquals(summary != null, proto.getStartWorkflow().getUserMetadata().hasSummary());
    Assert.assertEquals(details != null, proto.getStartWorkflow().getUserMetadata().hasDetails());

    ScheduleActionStartWorkflow restored = (ScheduleActionStartWorkflow) util.protoToAction(proto);
    Assert.assertEquals(summary, restored.getOptions().getStaticSummary());
    Assert.assertEquals(details, restored.getOptions().getStaticDetails());
    Assert.assertEquals(
        proto.getStartWorkflow().getUserMetadata(),
        util.actionToProto(restored, null).getStartWorkflow().getUserMetadata());
    Assert.assertEquals(
        proto.getStartWorkflow().hasUserMetadata(),
        util.actionToProto(restored, null).getStartWorkflow().hasUserMetadata());
  }

  @Test
  public void policyToProtoOmitsDefaultCatchupWindow() {
    Assert.assertFalse(util.policyToProto(SchedulePolicy.newBuilder().build()).hasCatchupWindow());
  }

  @Test
  public void policyToProtoIncludesExplicitCatchupWindow() {
    Assert.assertEquals(
        300L,
        util.policyToProto(
                SchedulePolicy.newBuilder().setCatchupWindow(Duration.ofMinutes(5)).build())
            .getCatchupWindow()
            .getSeconds());
  }

  @Test
  public void headerCodecRoundTripPreservesScheduleUpdates() {
    for (boolean enabled : new boolean[] {false, true}) {
      CodecDataConverter codecConverter =
          new CodecDataConverter(
              DefaultDataConverter.STANDARD_INSTANCE,
              Collections.singletonList(new PrefixPayloadCodec()),
              false);
      DataConverter converter = codecConverter;
      ScheduleProtoUtil util =
          new ScheduleProtoUtil(null, "namespace", Collections.emptyList(), converter);
      Header header = Header.empty();
      header.putAll(
          Collections.singletonMap(
              "_tracer-data", DefaultDataConverter.STANDARD_INSTANCE.toPayload("trace").get()),
          enabled);
      ScheduleActionStartWorkflow action =
          ScheduleActionStartWorkflow.newBuilder()
              .setWorkflowType("workflow")
              .setOptions(
                  WorkflowOptions.newBuilder().setWorkflowId("id").setTaskQueue("q").build())
              .setHeader(header)
              .build();
      ScheduleAction proto = util.actionToProto(action, null);
      Assert.assertEquals(
          enabled,
          proto
              .getStartWorkflow()
              .getHeader()
              .getFieldsOrThrow("_tracer-data")
              .getData()
              .startsWith(PrefixPayloadCodec.PREFIX));
      ScheduleActionStartWorkflow restored =
          (ScheduleActionStartWorkflow) util.protoToAction(proto);
      Assert.assertEquals(
          proto.getStartWorkflow().getHeader().getFieldsMap(), restored.getHeader().getValues());
      Assert.assertEquals(
          proto.getStartWorkflow().getHeader(),
          util.actionToProto(restored, null).getStartWorkflow().getHeader());
    }
  }

  @Test
  public void actionUsesInternalConverterWhileOptionsKeepConfiguredConverter() {
    DataConverter configured = DefaultDataConverter.newDefaultInstance();
    ScheduleClientOptions options =
        ScheduleClientOptions.newBuilder().setDataConverter(configured).build();
    ScheduleProtoUtil util =
        new ScheduleProtoUtil(
            null,
            options.getNamespace(),
            options.getContextPropagators(),
            ClientDataConverterFactory.forClient(configured));
    ScheduleActionStartWorkflow action =
        ScheduleActionStartWorkflow.newBuilder()
            .setWorkflowType("workflow-type")
            .setArguments(new TransferTypeTestModel("value"))
            .setOptions(
                WorkflowOptions.newBuilder().setWorkflowId("id").setTaskQueue("queue").build())
            .build();

    ScheduleAction proto = util.actionToProto(action, null);

    Assert.assertSame(configured, options.getDataConverter());
    Assert.assertEquals(
        "google.protobuf.StringValue",
        proto
            .getStartWorkflow()
            .getInput()
            .getPayloads(0)
            .getMetadataOrThrow("messageType")
            .toStringUtf8());
  }

  @Test
  public void versioningOverrideRoundTripPreservesPinnedAutoUpgradeAndOneTime() {
    ScheduleProtoUtil util =
        new ScheduleProtoUtil(
            null,
            "test-namespace",
            Collections.emptyList(),
            DefaultDataConverter.STANDARD_INSTANCE);
    WorkerDeploymentVersion version = new WorkerDeploymentVersion("my-deployment", "v1");

    ScheduleActionStartWorkflow pinnedAction =
        ScheduleActionStartWorkflow.newBuilder()
            .setWorkflowType("workflow")
            .setOptions(
                WorkflowOptions.newBuilder()
                    .setWorkflowId("id")
                    .setTaskQueue("q")
                    .setVersioningOverride(new VersioningOverride.PinnedVersioningOverride(version))
                    .build())
            .build();
    ScheduleAction pinnedProto = util.actionToProto(pinnedAction, null);
    ScheduleActionStartWorkflow pinnedRestored =
        (ScheduleActionStartWorkflow) util.protoToAction(pinnedProto);
    VersioningOverride pinnedOverride = pinnedRestored.getOptions().getVersioningOverride();
    Assert.assertTrue(pinnedOverride instanceof VersioningOverride.PinnedVersioningOverride);
    Assert.assertEquals(
        version, ((VersioningOverride.PinnedVersioningOverride) pinnedOverride).getVersion());
    Assert.assertEquals(
        pinnedProto.getStartWorkflow().getVersioningOverride(),
        util.actionToProto(pinnedRestored, null).getStartWorkflow().getVersioningOverride());

    ScheduleActionStartWorkflow autoUpgradeAction =
        ScheduleActionStartWorkflow.newBuilder()
            .setWorkflowType("workflow")
            .setOptions(
                WorkflowOptions.newBuilder()
                    .setWorkflowId("id")
                    .setTaskQueue("q")
                    .setVersioningOverride(new VersioningOverride.AutoUpgradeVersioningOverride())
                    .build())
            .build();
    ScheduleAction autoUpgradeProto = util.actionToProto(autoUpgradeAction, null);
    ScheduleActionStartWorkflow autoUpgradeRestored =
        (ScheduleActionStartWorkflow) util.protoToAction(autoUpgradeProto);
    Assert.assertTrue(
        autoUpgradeRestored.getOptions().getVersioningOverride()
            instanceof VersioningOverride.AutoUpgradeVersioningOverride);
    Assert.assertEquals(
        autoUpgradeProto.getStartWorkflow().getVersioningOverride(),
        util.actionToProto(autoUpgradeRestored, null).getStartWorkflow().getVersioningOverride());

    ScheduleActionStartWorkflow oneTimeAction =
        ScheduleActionStartWorkflow.newBuilder()
            .setWorkflowType("workflow")
            .setOptions(
                WorkflowOptions.newBuilder()
                    .setWorkflowId("id")
                    .setTaskQueue("q")
                    .setVersioningOverride(
                        new VersioningOverride.OneTimeVersioningOverride(version))
                    .build())
            .build();
    ScheduleAction oneTimeProto = util.actionToProto(oneTimeAction, null);
    ScheduleActionStartWorkflow oneTimeRestored =
        (ScheduleActionStartWorkflow) util.protoToAction(oneTimeProto);
    VersioningOverride oneTimeOverride = oneTimeRestored.getOptions().getVersioningOverride();
    Assert.assertTrue(oneTimeOverride instanceof VersioningOverride.OneTimeVersioningOverride);
    Assert.assertEquals(
        version,
        ((VersioningOverride.OneTimeVersioningOverride) oneTimeOverride).getTargetVersion());
    Assert.assertEquals(
        oneTimeProto.getStartWorkflow().getVersioningOverride(),
        util.actionToProto(oneTimeRestored, null).getStartWorkflow().getVersioningOverride());
  }

  @Test
  @SuppressWarnings("deprecation")
  public void protoToActionReadsDeprecatedVersioningOverrideFields() {
    ScheduleProtoUtil util =
        new ScheduleProtoUtil(
            null,
            "test-namespace",
            Collections.emptyList(),
            DefaultDataConverter.STANDARD_INSTANCE);
    ScheduleAction baseProto =
        util.actionToProto(
            ScheduleActionStartWorkflow.newBuilder()
                .setWorkflowType("workflow")
                .setOptions(
                    WorkflowOptions.newBuilder().setWorkflowId("id").setTaskQueue("q").build())
                .build(),
            null);

    ScheduleAction legacyPinnedProto =
        baseProto.toBuilder()
            .setStartWorkflow(
                baseProto.getStartWorkflow().toBuilder()
                    .setVersioningOverride(
                        io.temporal.api.workflow.v1.VersioningOverride.newBuilder()
                            .setBehavior(VersioningBehavior.VERSIONING_BEHAVIOR_PINNED)
                            .setPinnedVersion("legacy-dep.build-42")
                            .build()))
            .build();
    ScheduleActionStartWorkflow legacyPinned =
        (ScheduleActionStartWorkflow) util.protoToAction(legacyPinnedProto);
    Assert.assertTrue(
        legacyPinned.getOptions().getVersioningOverride()
            instanceof VersioningOverride.PinnedVersioningOverride);
    Assert.assertEquals(
        new WorkerDeploymentVersion("legacy-dep", "build-42"),
        ((VersioningOverride.PinnedVersioningOverride)
                legacyPinned.getOptions().getVersioningOverride())
            .getVersion());

    ScheduleAction legacyAutoProto =
        baseProto.toBuilder()
            .setStartWorkflow(
                baseProto.getStartWorkflow().toBuilder()
                    .setVersioningOverride(
                        io.temporal.api.workflow.v1.VersioningOverride.newBuilder()
                            .setBehavior(VersioningBehavior.VERSIONING_BEHAVIOR_AUTO_UPGRADE)
                            .build()))
            .build();
    ScheduleActionStartWorkflow legacyAuto =
        (ScheduleActionStartWorkflow) util.protoToAction(legacyAutoProto);
    Assert.assertTrue(
        legacyAuto.getOptions().getVersioningOverride()
            instanceof VersioningOverride.AutoUpgradeVersioningOverride);
  }
}
