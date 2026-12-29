
package io.temporal.workflow

import io.temporal.client.WorkflowClientOptions
import io.temporal.client.WorkflowOptions
import io.temporal.common.converter.DefaultDataConverter
import io.temporal.common.converter.JacksonJsonPayloadConverter
import io.temporal.common.converter.KotlinObjectMapperFactory
import io.temporal.internal.async.FunctionWrappingUtil
import io.temporal.internal.sync.AsyncInternal
import io.temporal.testing.internal.SDKTestWorkflowRule
import io.temporal.testing.internal.history.ExportHistory
import io.temporal.testing.internal.history.ReplayFactory
import io.temporal.testing.internal.history.ReplaySessions
import io.temporal.worker.WorkerFactoryOptions
import io.temporal.worker.WorkerOptions
import io.temporal.worker.WorkflowImplementationOptions
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class KotlinAsyncChildWorkflowTest {

  @Rule
  @JvmField
  var testWorkflowRule: SDKTestWorkflowRule = SDKTestWorkflowRule.newBuilder()
    .setWorkflowTypes(ParentWorkflowImpl::class.java, ChildWorkflowImpl::class.java)
    .setWorkflowClientOptions(
      WorkflowClientOptions.newBuilder()
        .setDataConverter(DefaultDataConverter(JacksonJsonPayloadConverter(KotlinObjectMapperFactory.new())))
        .build()
    )
    .build()

  @WorkflowInterface
  interface ChildWorkflow {
    @WorkflowMethod
    fun execute(): Int
  }

  class ChildWorkflowImpl : ChildWorkflow {
    override fun execute(): Int {
      return 0
    }
  }

  @WorkflowInterface
  interface ParentWorkflow {
    @WorkflowMethod
    fun execute()
  }

  class ParentWorkflowImpl : ParentWorkflow {
    override fun execute() {
      val childWorkflow = Workflow.newChildWorkflowStub(ChildWorkflow::class.java)
      assertTrue(
        "This has to be true to make Async.function(childWorkflow::execute) work correctly as expected",
        AsyncInternal.isAsync(childWorkflow::execute)
      )
      assertTrue(
        "This has to be true to make Async.function(childWorkflow::execute) work correctly as expected",
        AsyncInternal.isAsync(FunctionWrappingUtil.temporalJavaFunctionalWrapper(childWorkflow::execute))
      )
      Async.function(childWorkflow::execute).get()
    }
  }

  class HistoryReplayFactory : ReplayFactory {
    override fun create(): ReplayFactory.Session = ReplaySessions.withConfiguration(
      WorkflowClientOptions.newBuilder()
        .setNamespace(SDKTestWorkflowRule.NAMESPACE)
        .setDataConverter(DefaultDataConverter(JacksonJsonPayloadConverter(KotlinObjectMapperFactory.new())))
        .build(),
      WorkerFactoryOptions.getDefaultInstance(),
      WorkerOptions.getDefaultInstance(),
      WorkflowImplementationOptions.getDefaultInstance(),
      ParentWorkflowImpl::class.java,
      ChildWorkflowImpl::class.java
    )
  }

  @Test
  @ExportHistory(
    HistoryReplayFactory::class,
    kotlinCompilerVersion = "1.9.24",
    kotlinCompilerArguments = [
      "-language-version", "1.5",
      "-module-name", "temporal-kotlin_test",
      "-Xopt-in=kotlin.RequiresOptIn"
    ]
  )
  fun asyncChildWorkflowTest() {
    val client = testWorkflowRule.workflowClient
    val options = WorkflowOptions.newBuilder().setTaskQueue(testWorkflowRule.taskQueue).build()
    val workflowStub = client.newWorkflowStub(ParentWorkflow::class.java, options)
    workflowStub.execute()
  }
}
