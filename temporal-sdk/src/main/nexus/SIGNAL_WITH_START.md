# Signal with start inside workflows

The generated workflow API atomically signals an external workflow, starting it
when necessary. It requires a server supporting the system workflow service with
`history.enableSignalWithStartFromWorkflow` enabled.

```java
ExternalWorkflowStub external = Workflow.signalWithStartWorkflow(
    "TargetWorkflow", new Object[] {input},
    "notify", new Object[] {signal},
    SignalWithStartWorkflowOptions.newBuilder()
        .setWorkflowId("target")
        .setTaskQueue("target-queue")
        .setWorkflowRunTimeout(timeout)
        .build());
```

Import `Workflow`, `SignalWithStartWorkflowOptions`, and `ExternalWorkflowStub`
from `io.temporal.workflow`. The generated options builder contains the API's
options, including timeouts, retry policy, memo, conflict policy, and flattened
static summary/details setters. Task queue defaults to the calling workflow's
task queue at invocation; an explicit task queue overrides it. Options can be
built outside a workflow and reused without capturing workflow context. The
workflow ID can be omitted for typed calls and is required for name-based calls before
dispatch. Only the workflow and signal references or
names and their inputs are direct parameters. Every overload requires a non-null
options object. The request
is constructed internally. Namespace defaults to the caller's namespace. Request ID is omitted:
the system service manages it.

The call returns after signal delivery/start completes. The returned external
stub supports further signals and cancellation. Use
`Async.function(() -> Workflow.signalWithStartWorkflow(workflowType, args,
signalName, signalArgs, options))` for a promise.

Signal with start uses `executeSignalWithStartWorkflow`, not ordinary
`executeNexusOperation` interception. `WorkflowOutboundCallsInterceptorBase`
forwards the specific hook to the next interceptor. Direct implementations of
`WorkflowOutboundCallsInterceptor` must implement that hook and call
`next.executeSignalWithStartWorkflow(input)` to forward it, just like other
outbound operations. The generated `SystemNexusWorkflowOutboundInterceptor.Base`
provides typed forwarding, while its generated `Terminal` implements the typed
hooks through `executeSystemNexusOperation`. `SyncWorkflowContext` supplies that
terminal transport without re-entering the interceptor chain. Adding operations
does not require handwritten forwarding or terminal methods.

Like the Go bindings, WIT selects the embedded header field with
`@nexus.context-propagation`. The generated Java terminal merges configured
context propagators after typed interception, using the destination workflow's
serialization context. Only producers opting into `encodeHeaders()` use the
header codec. Interceptor-supplied wire-ready payloads and legacy propagator
headers are preserved without another codec layer. These are workflow payload
headers, separate from Nexus transport headers.

The typed overload checks workflow and signal arguments against their interface:

```java
ExternalWorkflowStub external = Workflow.signalWithStartWorkflow(
    target::run, input,
    target::notifySignal, signal,
    SignalWithStartWorkflowOptions.newBuilder()
        .setTaskQueue("target-queue").setWorkflowRunTimeout(timeout).build());
```

Create `target` with `Workflow.newExternalWorkflowStub(TargetWorkflow.class, "target")`.
Typed calls derive their destination ID from this workflow reference. A supplied
ID must match it. A workflow reference pinned to a run ID is rejected because
signal-with-start cannot honor that restriction. The signal reference provides
its name and arguments; its workflow ID and run ID are ignored. Options are not
modified, so ID-less options can be reused with different workflow references.
Pass bound workflow and signal methods followed directly by their arguments.
Typed overloads cover zero through six workflow arguments and zero or one signal
argument, including void workflow methods. Other arities use the name-based API.
The compiler checks arguments and retains generic workflow result information in
the functional interface. The operation itself returns an external stub, not the
workflow result.

The existing external invocation handler probes method names, arguments, result
types, target execution, and the original annotated method using scoped
thread locals. It sends no commands while probing and restores normal invocation
behavior afterward, including on failure. The probe captures the original method
metadata from the actual stub invocation, without inspecting serialized lambdas.
Query/update methods, missing calls, and repeated calls are rejected. Both APIs
take invocation arguments directly; options do not contain argument fields.
Both forms support `Async.function`.

Typed calls merge the workflow method's `@MethodRetry` and `@CronSchedule` with
explicit retry/cron options, matching the client SDK. Retry fields use
`RetryOptions.merge(annotation, explicitOptions)`; explicit non-default settings
take precedence over annotation values. Cron uses the annotation when the
explicit value is null; an explicit empty string disables the annotated schedule.
The signal method's annotations are not used for these fields. Defaults apply
when retry/cron options are unset. Untyped calls have no method annotations to merge.

The shared WIT declares `@nexus.merge-from-function function="workflow"` hooks
on the retry and cron fields. Java generation retains the function's raw probe
metadata and calls the selected SDK merge helpers, without synthesizing
`WorkflowOptions` or hardcoding retry/cron policy in the generator. This directive
currently affects Java only.

The shared ID field uses the same `merge-from-function` hook, referring to the
workflow function. Required values are validated after resolution; no extra
identity-specific generator metadata is needed. Other options use their
explicit values and existing defaults.

`Workflow` inherits generated operations from `WorkflowOperations`. New WIT
operations become available after regeneration, without adding handwritten
options, capture proxies, stubs, or facade methods. The output transform, request
fields, and serialization-context hook are declared in WIT. The converter uses
the destination namespace and workflow ID for nested payloads, codecs, and
failures; the outer system envelope remains server-readable.

`SystemSignalWithStartIntegrationTest` verifies this converter selection against a
supporting server with a signing codec, overlapping calls to distinct destination
workflows, payload inspection in history, and replay. Both scenarios run with
external storage disabled and enabled at a zero-byte offload threshold, with
both ordinary and batch-packing codecs. The batch codec packs three workflow
arguments, including a null, into one payload. The receiving workflow decodes
them using its declared argument types and arity. The
storage cases verify nested references in history, inline system envelopes,
retrieval during workflow execution, and destination codec metadata after
retrieval. They also assert that storage selectors receive the destination
namespace, workflow ID, and workflow type, with no run ID, rather than the caller.
Replaying both caller and target histories also exercises retrieval
of stored workflow and signal inputs. Converter unit tests cover valid and
unknown versioning override shapes; unknown shapes are rejected.

This operation serializes the request and deserializes a response with no user
payloads. Generated request-model decoding of argument sequences is explicitly
unsupported: the shared Temporal `payloads` binding delegates to a support helper
that throws `UnsupportedOperationException`, rather than partially decoding an
unknown-length batch. This does not affect server-side workflow argument decoding.
Future operations returning embedded payloads must use generic response
models and propagate concrete result types from the API to transfer conversion.

## Real-server tests

The repository's dev-server profile enables the operation on its pinned server.
Run the signal-with-start, codec-context, external storage, and replay tests with:

```sh
./gradlew --offline :temporal-sdk:test \
  --tests 'io.temporal.workflow.nexus.SystemSignalWithStartIntegrationTest' \
  -PtestServer=dev-server
```
