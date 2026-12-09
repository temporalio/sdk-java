package io.temporal.internal.history;

import io.temporal.api.command.v1.Command;
import io.temporal.api.command.v1.RecordMarkerCommandAttributes;
import io.temporal.api.common.v1.Payloads;
import io.temporal.api.history.v1.HistoryEvent;
import io.temporal.api.history.v1.MarkerRecordedEventAttributes;
import io.temporal.api.workflowservice.v1.RespondWorkflowTaskCompletedRequest;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import javax.annotation.Nullable;

public class LocalActivityMarkerUtils {
  public static final String MARKER_NAME = "LocalActivity";
  public static final String MARKER_ACTIVITY_ID_KEY = "activityId";
  public static final String MARKER_ACTIVITY_TYPE_KEY = "type";
  public static final String MARKER_ACTIVITY_RESULT_KEY = "result";
  public static final String MARKER_ACTIVITY_INPUT_KEY = "input";
  public static final String MARKER_TIME_KEY = "time";
  public static final String MARKER_METADATA_KEY = "meta";
  // Deprecated in favor of result. Still present for backwards compatibility.
  private static final String MARKER_DATA_KEY = "data";
  private static final List<String> SDK_DETAIL_KEYS =
      Arrays.asList(
          MARKER_ACTIVITY_ID_KEY, MARKER_ACTIVITY_TYPE_KEY, MARKER_TIME_KEY, MARKER_METADATA_KEY);

  /**
   * Runs {@code store} with the details the SDK writes for itself taken out of the local activity
   * markers in {@code completion}, then puts them back. They are never large, and keeping them
   * inline lets a marker be read, and the context of its other payloads chosen, without a driver.
   * If {@code store} throws, they are not put back, since the completion is then not sent.
   */
  public static void storeWithoutSdkDetails(
      RespondWorkflowTaskCompletedRequest.Builder completion, Runnable store) {
    Map<Integer, Map<String, Payloads>> sdkDetailsByCommand = new HashMap<>();
    for (int i = 0; i < completion.getCommandsCount(); i++) {
      Command command = completion.getCommands(i);
      if (!command.hasRecordMarkerCommandAttributes()
          || !MARKER_NAME.equals(command.getRecordMarkerCommandAttributes().getMarkerName())) {
        continue;
      }
      RecordMarkerCommandAttributes.Builder marker =
          completion.getCommandsBuilder(i).getRecordMarkerCommandAttributesBuilder();
      Map<String, Payloads> sdkDetails = new HashMap<>();
      for (String key : SDK_DETAIL_KEYS) {
        Payloads details = marker.getDetailsMap().get(key);
        if (details != null) {
          sdkDetails.put(key, details);
          marker.removeDetails(key);
        }
      }
      sdkDetailsByCommand.put(i, sdkDetails);
    }
    store.run();
    for (Map.Entry<Integer, Map<String, Payloads>> entry : sdkDetailsByCommand.entrySet()) {
      completion
          .getCommandsBuilder(entry.getKey())
          .getRecordMarkerCommandAttributesBuilder()
          .putAllDetails(entry.getValue());
    }
  }

  /**
   * @param event {@code HistoryEvent} to inspect
   * @return true if the event has a correct structure for a local activity
   */
  public static boolean hasLocalActivityStructure(HistoryEvent event) {
    return MarkerUtils.verifyMarkerName(event, MARKER_NAME);
  }

  @Nullable
  public static String getActivityId(MarkerRecordedEventAttributes markerAttributes) {
    return MarkerUtils.getValueFromMarker(markerAttributes, MARKER_ACTIVITY_ID_KEY, String.class);
  }

  @Nullable
  public static String getActivityTypeName(MarkerRecordedEventAttributes markerAttributes) {
    return MarkerUtils.getValueFromMarker(markerAttributes, MARKER_ACTIVITY_TYPE_KEY, String.class);
  }

  @Nullable
  public static Payloads getResult(MarkerRecordedEventAttributes markerAttributes) {
    Map<String, Payloads> detailsMap = markerAttributes.getDetailsMap();
    Payloads result = detailsMap.get(LocalActivityMarkerUtils.MARKER_ACTIVITY_RESULT_KEY);
    if (result == null) {
      // Support old histories that used "data" as a key for "result".
      result = detailsMap.get(LocalActivityMarkerUtils.MARKER_DATA_KEY);
    }
    return result;
  }

  @Nullable
  public static Long getTime(MarkerRecordedEventAttributes markerAttributes) {
    return MarkerUtils.getValueFromMarker(markerAttributes, MARKER_TIME_KEY, Long.class);
  }

  @Nullable
  public static LocalActivityMarkerMetadata getMetadata(
      MarkerRecordedEventAttributes markerAttributes) {
    return MarkerUtils.getValueFromMarker(
        markerAttributes, MARKER_METADATA_KEY, LocalActivityMarkerMetadata.class);
  }
}
