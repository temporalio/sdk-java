package io.temporal.payload.storage;

import io.temporal.common.Experimental;

/**
 * Identity of the workflow, activity or Nexus operation a payload is being stored on behalf of.
 * Provided on a best-effort basis on the storing side only; some fields may be absent. Implemented
 * by {@link StorageDriverWorkflowInfo}, {@link StorageDriverActivityInfo} and {@link
 * StorageDriverNexusInfo}. More kinds may be added, so handle a target of an unknown kind.
 */
@Experimental
public interface StorageDriverTargetInfo {}
