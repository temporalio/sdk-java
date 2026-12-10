<!--
High-level release notes.
Loosely based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/).

When your PR includes a user-facing change, add an entry below under the
appropriate heading (create the heading if it does not yet exist). Within
each heading content can be free-form. Feel free to include examples, links
to docs, or any other relevant information.

### :boom: Breaking Changes — removed or backwards-incompatible features
### Added                   — new features
### Changed                 — changes in existing functionality
### Deprecated              — soon-to-be-removed features
### Fixed                   — notable bug fixes
### Security                — notable security fixes
-->

# Changelog

## [Unreleased]

### Added
- Experimental `WorkerOptions` for bounded recovery from Local Activity executor exhaustion
  (issue #2823):
  - `setLocalActivityAbandonTimedOutExecutions` (default `true`) releases the slot permit of a Local
    Activity attempt that reaches a terminal StartToClose, ScheduleToClose or ScheduleToStart
    timeout while its user code is still running, so other Local Activities and retries can use
    that slot. User code is not interrupted or terminated: it keeps running on its thread, and a
    retry may run concurrently with it. See *Changed* for the default and for what disabling it
    does.
  - `setLocalActivityMaxAbandonedExecutions` (default `0`) sets the number of executor threads, in
    addition to the Local Activity slot limit, available to abandoned executions. It applies to
    platform-thread executors only. With virtual threads
    (`setUsingVirtualThreadsOnLocalActivityWorker`) every attempt runs on its own virtual thread, so
    abandoned executions that never return are **not** bounded by this setting and accumulate. It
    has no effect when abandonment is disabled.
  - `setDefaultLocalActivityScheduleToStartTimeout` (default unset) applies a ScheduleToStart
    timeout to Local Activities that do not configure one explicitly, which also bounds how long a
    Local Activity can wait for a slot. When configured it must be at least 1 millisecond.
- `SlotReleaseReason.abandoned()` and `SlotReleaseReason.Abandoned`, a new reason passed to
  `SlotSupplier.releaseSlot` when a slot is released because its attempt reached a terminal timeout
  while the user code is still running. Custom `SlotSupplier` implementations can receive it.

### Changed
- Timed-out Local Activity attempts now release their slot permit by default
  (`setLocalActivityAbandonTimedOutExecutions` defaults to `true`). Previously a timed-out attempt
  kept its permit until its user code returned, so user code that never returned consumed Local
  Activity capacity permanently. The `WORKER_TASK_SLOTS_USED` and `WORKER_TASK_SLOTS_AVAILABLE`
  metrics now count held permits, not busy threads. Passing `false` restores permit retention
  only: the timed-out attempt keeps its permit until its user code returns and
  `setLocalActivityMaxAbandonedExecutions` is ignored. It does **not** disable the bounded executor
  handoff, the wait for a slot that ends when the Local Activity completes, or the terminal failure
  described next.
- A Local Activity attempt that cannot get an executor thread within about 5 seconds now fails the
  Local Activity with a terminal ScheduleToStart timeout, instead of blocking dispatch
  indefinitely. The failure carries the previous attempt's failure as its cause when there is one,
  is not retried, and is recorded in the workflow history like any other Local Activity timeout.
  It applies to platform-thread executors only, and a worker shutdown interrupting the wait does
  not produce it. With the default of `0` additional executor threads the executor has exactly as
  many threads as Local Activity slots: while an abandoned attempt's thread is still running, a
  retry or another Local Activity that finds every thread busy waits up to about 5 seconds for one
  to free and then fails this way. Configure `setLocalActivityMaxAbandonedExecutions` with a
  positive value to reserve extra threads for them.

### Fixed
- Graceful worker factory shutdown keeps the shared worker-command poller available while
  activities drain and lets supported servers complete its outstanding poll.
- Fixed a Local Activity waiting indefinitely for an execution slot, with its workflow left running
  and nothing recorded in history, after other Local Activities blocked in user code exhausted the
  worker's capacity (issue #2823). Permits of timed-out attempts are now released, and a Local
  Activity that cannot get an executor thread fails with a ScheduleToStart timeout. Blocked threads
  are not terminated: they stay occupied until the user code returns.
- Fixed `FixedSizeSlotSupplier` losing a slot permit when a reservation was aborted at the same
  moment its permit was granted. The granted permit is now returned to the supplier.
  `FixedSizeSlotSupplier` is the default slot supplier of the Workflow, Activity, Nexus and Local
  Activity workers, so this applies to all of them, for example when a poller is interrupted while
  waiting for a slot.

## [1.42.0] - 2026-12-08

### :boom: Breaking Changes
- Removed `io.temporal:temporal-spring-ai` from the SDK BOM after publishing the relocation POM in 1.41.0 and 1.41.1.
  Declare `io.temporal:spring-ai` with an explicit version for
  [the standalone integration](https://github.com/temporalio/ai-integrations/tree/main/java/spring-ai).
  Spring AI 1 / Spring Boot 3 applications should pin `io.temporal:temporal-spring-ai:1.40.x` until they migrate.
- `WorkflowOutboundCallsInterceptor` has new `getVersion(..., GetVersionOptions)`,
  `upsertTypedSearchAttributes(UpsertSearchAttributesOptions, ...)`, and
  `upsertMemo(Map, UpsertMemoOptions)` methods. Implementations that don't extend
  `WorkflowOutboundCallsInterceptorBase` need to add them, and Base subclasses override them to see calls with options.
- **Experimental**: Temporal operation start handlers, including `@TemporalOperation` methods, now
  accept only `(TemporalNexusClient, input)`. Cancellation overrides now accept only their typed
  input. `TemporalOperationStartContext` and `TemporalOperationCancelContext` have been removed.
  Use `Nexus.getOperationContext().getInfo()` for service, operation, a read-only handler
  invocation cancellation token, and the start request ID (`getRequestId()`, which returns `null`
  in cancel handlers).
  Request headers remain available to interceptors. Callbacks and Nexus links are no longer exposed
  to Temporal operation handlers.
- **Update Prometheus queries that rely on exact RPC metric label sets.** Adding `worker_commands`
  changes series identity.

### Added
- Experimental Event Groups associate related workflow commands so their history events can be
  viewed together. Create a group with `Workflow.newEventGroup` and attach it either by running
  commands inside `EventGroup.run` or by calling `addEventGroups` on the command's options. Signal
  and update handlers receive an implicit group for the signal event or update that invoked them.
- `@TemporalOperation` methods can return their output directly for synchronous completion.
  Existing methods returning `TemporalOperationResult`, including asynchronous results, remain
  supported.
- **Experimental**: Worker heartbeats now report the types of the external storage drivers configured
  on the worker's client, listing each type once.
- **Experimental**: Worker heartbeats now report optional plugin versions. Set a version with
  `SimplePlugin.Builder.setVersion` or override `WorkerPlugin.getVersion`. When multiple plugins
  share a name, the first registration is reported (client plugins before worker factory plugins).
- Added the experimental `temporal-aws-secrets-manager` module, a `temporal-envconfig` extension that loads the client
  API key and mTLS material from AWS Secrets Manager secret IDs.
- `temporal-aws-lambda` now loads Temporal client credentials from AWS Secrets Manager when secret IDs are configured
  with `TEMPORAL_EXT_AWS_SECRETS_MANAGER_*` environment variables or in the TOML config.
- Spring Boot now auto-configures `ActivityClient` for root and non-root namespaces, with namespace-specific
  data converters, options customization, and root activity client interceptor registration.
- Spring Boot now provides singleton `NexusClient` beans for the root and configured non-root namespaces,
  with namespace-specific data converters and `TemporalOptionsCustomizer<NexusClientOptions.Builder>`
  customization. `NexusClientInterceptor` beans are automatically registered for the root client.
- **Experimental**: External storage in clients and in workflow, activity, and Nexus workers can now read references
  that were encoded with the configured payload codec and marked with `__temporal_external_storage_reference` metadata.
- Added experimental Google Cloud Storage external payload storage through the optional
  `temporal-payload-storage-gcsdriver` and `temporal-payload-storage-gcsdriver-gcssdk` modules.
  Uploads skip objects that already exist and never overwrite them, buckets can be chosen per
  payload, and downloads are verified against their SHA-256 hash. The Google client adapter runs
  calls on its own thread pool or on an application-supplied executor.

### Changed
- Upgraded gRPC Java from 1.76.0 to 1.86.0. The bundled BoringSSL provider prefers the
  hybrid post-quantum `X25519MLKEM768` key-exchange group for TLS 1.3. Negotiation depends
  on the active TLS provider, runtime, client configuration, and server or TLS terminator.
  **This does not add post-quantum certificate authentication.**
- Updated Cloud API bindings to v0.27.0, including opt-in user group memberships, projects,
  project-scoped custom roles, and caller rate limits.
- **Experimental**: Workflow and Activity tasks that fail because of external storage now report the
  `EXTERNAL_STORAGE_FAILURE` cause, are counted with `failure_reason="ExternalStorageError"`, and fail with an
  `ExternalStorageException` application failure whose cause is the driver's error.
- **Experimental**: The TMPRL1105 error (an external storage reference with no external storage configured) is now a
  `TemporalException` instead of a `DataConverterException`.

### Fixed
- Worker, poller, and Nexus task metrics exclude the internal worker-command worker by default.
  Set `TEMPORAL_ENABLE_WORKER_COMMAND_METRICS=true` at startup to include its metrics with
  `task_queue=temporal-sys-worker-commands`.
  Standard RPC metrics distinguish command traffic with `worker_commands=true` and report
  `worker_commands=false` for other calls. Worker-command poll and reply failure logs include the
  control queue.
- **Experimental**: An Activity task whose external storage a forced worker shutdown interrupts now fails with
  `ActivityWorkerShutdownException`, as an Activity that the shutdown interrupts does, instead of an external storage
  failure, and is no longer counted with `failure_reason="ExternalStorageError"`.
- Autoscaling workflow pollers now prioritize meaningful sticky backlog up to the sticky pool's
  target and use advertised slot capacity to balance sticky and non-sticky admission. Without an
  advertised maximum, additional polls of one queue type wait until the other has an active poll.
  Unlike Core, Java does not use workflow cache size as a fallback slot bound.
- `toString()` of `WorkflowServiceStubsOptions`, `OperatorServiceStubsOptions` and `CloudServiceStubsOptions` now
  includes the fields inherited from `ServiceStubsOptions`. gRPC headers are rendered by name only, so values such as
  credentials set through `setHeaders` no longer appear in logs.
- The JavaDoc of `WorkflowClient.startUpdate` and `WorkflowClient.startUpdateWithStart` no longer describes these calls
  as asynchronous.
- Concurrent Nexus operations on the same worker no longer risk being executed by another
  operation's handler. The shared Nexus interceptor middleware kept each request's root
  interceptor in an instance field, which a concurrent request could overwrite.
- The Javadoc for `Workflow.randomUUID()` now explains that UUIDs are reproduced during replay
  but change for calls after a workflow reset point (#3238).
- Client request metrics (`temporal_long_request_latency` etc.) now always carry the `update_name` tag (default
  `none`), fixing Prometheus tag-key conflicts when Workflow Updates are used (#3210).
- Spring Boot now applies `TemporalOptionsCustomizer` beans in the same order as an injected
  list of beans, honoring `Ordered`, `PriorityOrdered`, and ordering annotations (#3244).

## [1.41.1] - 2026-11-16

### Fixed
- Fixed workflow updates hanging against the native time-skipping test server due to missing
  protobuf reflection metadata.

## [1.41.0] - 2026-11-16

### :boom: Breaking Changes
- `WorkflowOutboundCallsInterceptor` has new `sleep(Duration, TimerOptions)` and
  `await(Duration, TimerOptions, String, Supplier)` methods. Implementations that don't extend
  `WorkflowOutboundCallsInterceptorBase` need to add them, and Base subclasses override them to see calls with options.
- **Experimental**: A `@TemporalOperation` handler can now send only one signal per operation invocation; `signal`
  and `signalWithStart` count toward the same limit. While the first signal is in flight, or after it succeeds, a
  second signal to any workflow throws a `BAD_REQUEST` `HandlerException`. If the first signal fails, the handler can
  signal again. `signalWithStart` from such a handler also requires an explicit workflow ID, since a defaulted ID
  differs on each retried Nexus task and would start another workflow.
- Workers now retryably fail a workflow or activity task whose payloads exceed the namespace's size
  limit, instead of sending it to the server. Disable with
  `WorkerOptions.Builder.setDisablePayloadErrorLimit`; tune warnings with the experimental
  `WorkflowServiceStubsOptions.Builder.setPayloadLimits`.

### Added
- Tracing options and `ContextPropagator.encodeHeaders()` can opt into header processing using
  the configured client's payload codec. Only opted-in producers' output is encoded, while
  application-supplied wire-ready headers are unchanged. Receiving consumers use private decoded
  views. Existing propagators default to false; custom converter wrappers can expose their codec
  through `PayloadCodecProvider`.
- Poller pools now report their poller target to the server on each poll and in the worker
  heartbeat, covering workflow, sticky workflow, activity, and Nexus pools. An autoscaling pool
  reports its current target, a fixed-size pool its configured size. (We'll use this count on the
  server side for now for load balancing pollers between workers, and for creating a per-worker
  poller count metric.)
- Applications can use the experimental `@TransferTypeConvertible` annotation and
  `TransferTypeConverter` interface to convert top-level model values to transfer types. The SDK
  applies this conversion to workflow, activity, Nexus, and schedule payloads, including failure
  details. `WorkflowClient.getOptions().getDataConverter()` returns the transfer-aware converter
  that the client uses.
- Worker heartbeats now report detected Graal native-image and Kotlin runtimes alongside the JVM
  version. Detection is best effort and respects the worker environment information opt-out.
  Factory registration overloads accept an implementation class for runtime detection, including
  Spring Boot workflow registrations.
- Added experimental `Copyable<T>` for isolated in-process copies. Local activities copy
  eligible inputs for each attempt and outputs for live execution, preserving history serialization
  and replay. Deeply immutable values may return themselves.
- Added experimental `ChildWorkflowOptions.Builder.setVersioningOverride` and
  `VersioningOverride.OneTimeVersioningOverride` for explicit pinned, auto-upgrade, and one-time
  child workflow routing. Invalid child overrides are reported as `InvalidVersioningOverrideFailure`
  under `ChildWorkflowFailure`.
  Child workflow overrides and one-time routing require Temporal Server 1.32.0 or later.
- Added experimental client config extensions to `temporal-envconfig`. Extensions implement
  `ClientConfigExtension`, read their own config from `profile.<profile>.ext.<name>` TOML tables
  (exposed as `ClientConfigProfile.getExt()`) and env vars, and are passed via
  `LoadClientConfigProfileOptions.Builder.setExtensions` to contribute service stubs plugins to
  `ClientConfigProfile.toWorkflowServiceStubsOptions()`. Strict mode does not reject keys under
  `ext`.
- `WorkerFactoryOptions.Builder.setLoggerTagPrefix` that can be used to customized structured logging tags (MDC keys)
  set by Temporal SDK in worker context.
- Spring Boot: the `workers` attribute of `@WorkflowImpl`, `@ActivityImpl` and `@NexusServiceImpl` now resolves property
  placeholders such as `${my.worker.name}`, as `taskQueues` already does.
- `Workflow.sleep(Duration, TimerOptions)` and `Workflow.await(Duration, TimerOptions, Supplier)` let workflows set a
  summary on the timer behind a sleep or a timed await, like `Workflow.newTimer(Duration, TimerOptions)` already does.
- Add nonblocking `Async.await` overloads whose promises complete when a workflow condition becomes true or a timeout expires.
- Workflow tasks taking longer than 5 seconds now log a `[TMPRL1104]` warning reporting the task duration and the
  external storage downloads and uploads that contributed to it. The threshold is configurable with the
  `TEMPORAL_WORKFLOW_TASK_DURATION_WARN_SECONDS` environment variable.
- Nexus operation handlers now forward inbound callback links to the workflows and signals they start, instead of
  dropping them.
- Nexus handlers now propagate `NexusSerializationContext` to the workflows, workflow updates, and
  standalone activities they start. These use it only for their results and failures, which are
  returned to the Nexus caller. Standalone activities also use it for their heartbeat details, which
  the server includes in their timeout failures.
  To complete such an activity asynchronously, read the context from
  `ActivityInfo.getNexusSerializationContext()`, store it with the task token, and pass it to
  `ActivityCompletionClient.withContext(NexusSerializationContext)`.
- **Experimental**: `ActivityClient` and `ScheduleClient` now support external storage when configured with
  `ActivityClientOptions.Builder.setExternalStorage` or `ScheduleClientOptions.Builder.setExternalStorage`.
- **Experimental**: `StorageDriverStoreContext` and `StorageDriverSelectContext` now have `getNamespace()`, returning
  the namespace of the client or worker performing the store.

### Changed
- **Experimental**: The S3 storage driver now writes payloads stored without a workflow or activity target under
  `v0/ns/{namespace}/d/sha256/{hash}`, using the namespace of the storing client or worker (`null` when it is
  unknown), instead of `v0/d/sha256/{hash}`. Existing objects remain retrievable.
- **Experimental**: `signal` and `signalWithStart` called from a `@TemporalOperation` handler now reuse the
  operation's request ID, so a retried Nexus task no longer delivers the same signal twice. Signals sent from other
  Nexus operation handlers keep an independent request ID per call and are not deduplicated.
- Moved the Spring AI integration to [temporalio/ai-integrations](https://github.com/temporalio/ai-integrations/tree/main/java/spring-ai).
  `io.temporal:temporal-spring-ai` now publishes a one-time relocation POM to `io.temporal:spring-ai:0.1.0`;
  the integration is versioned independently of the SDK. The standalone release requires Java 17+, Spring AI 2,
  Spring Boot 4, and Temporal Java SDK 1.40.0+. Spring AI 1 / Spring Boot 3 applications should remain on
  `io.temporal:temporal-spring-ai:1.40.x` until they migrate. Existing Spring AI 1 workflow histories are not
  replay-compatible; complete those executions or use separate worker deployments.
- Release notes for all future releases are now in a single CHANGELOG.md file. `releases` directory with old release
  notes is kept for historical reference.
- Added versioned scheduling for asynchronous Temporal stub calls. When enabled, switching between a stub method
  reference such as `Async.function(activities::first)` and an equivalent lambda such as
  `Async.function(() -> activities.first())` preserves command order during replay. The call runs on a workflow thread,
  so workflow outbound interceptors can wait while scheduling it. The flag remains disabled by default, and existing
  unflagged histories retain their previous behavior.
- `TemporalDevServer`, `TemporalDevServerOptions`, `TestWorkflowEnvironment.startLocal`, and the `useDevServer` methods
  of `TestWorkflowRule` and `TestWorkflowExtension` are no longer marked experimental. `TemporalDevServerOptions` remain
  specific to the Temporal CLI dev server implementation and may no longer be valid if that implementation changes.

### Fixed
- Skipped `Workflow.mutableSideEffect` calls made with the new recovery flag enabled no longer
  leave invalid marker commands after cache eviction or a worker restart. The flag remains disabled
  by default in this release to preserve replay compatibility during SDK rollout.
- `RetryOptions.merge` now accepts partially configured policies, preserving unset initial intervals
  and backoff coefficients until validation or annotation merging supplies them.
- Fixed workflow task completion pagination, which threw `UnsupportedOperationException` before
  sending the first page. A completion that needed pagination timed out on every attempt instead
  of being sent. The same fix lets `RpcRetryOptions.newBuilder(options).addDoNotRetry(...)` extend
  existing options, which also threw `UnsupportedOperationException`.
- `RpcRetryOptions` no longer changes when the builder that created it is reused. Previously,
  `addDoNotRetry` calls made after `build()` or `validateBuildWithDefaults()` also appeared in
  the options already built.
- Schedule action headers are now preserved when describing and updating a schedule.
- `ActivityClient` now sends the `temporal-namespace` gRPC header like `WorkflowClient` and `ScheduleClient` do,
  so standalone activity calls are no longer rejected with `PERMISSION_DENIED` by namespace-scoped auth (e.g.
  Temporal Cloud API keys).
- The Java 8 entry of `Jackson3JsonPayloadConverter` in the multi-release jar now declares the same public API as the
  Java 17 class, including the `JsonMapper` constructor and `newDefaultJsonMapper(boolean)`. Tools that compile against
  the base entry, such as IntelliJ's build system, no longer reject `new Jackson3JsonPayloadConverter(mapper)`.
- Kotlin `Async` method references compiled with Kotlin 2.4 now retain their inline behavior,
  preventing `NonDeterministicException` when replaying workflows started with Kotlin 2.2. For
  workflows already started with Kotlin 2.4 and SDK 1.40 or earlier, set the
  `temporal.kotlin.disableStaticAdapterUnwrapping` JVM system property to preserve the previous
  behavior during replay.
- Test server now honors retry expiration deadlines that fall exactly on a whole second. Previously such deadlines were
  ignored and retries were scheduled past them instead of failing with `RETRY_STATE_TIMEOUT`.
- Worker heartbeats now list each plugin name once. Previously a plugin registered on both the
  `WorkflowClient` and the `WorkerFactory` was listed twice.
- Activity workers now report `activity_schedule_to_start_latency` once per activity task, measured up to the time the
  worker receives the task. Previously each task reported it twice, once with the activity type and workflow type tags,
  and measured it up to the server start time.

## Previous releases

Changelogs for releases 1.40 and older are available in [releases](/releases) directory.
