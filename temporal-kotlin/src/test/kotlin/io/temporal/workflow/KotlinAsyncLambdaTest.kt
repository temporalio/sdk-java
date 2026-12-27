
package io.temporal.workflow

import io.temporal.client.WorkflowClientOptions
import io.temporal.client.WorkflowOptions
import io.temporal.common.converter.DefaultDataConverter
import io.temporal.common.converter.JacksonJsonPayloadConverter
import io.temporal.common.converter.KotlinObjectMapperFactory
import io.temporal.internal.async.FunctionWrappingUtil
import io.temporal.internal.sync.AsyncInternal
import io.temporal.testing.internal.SDKTestWorkflowRule
import org.junit.Assert
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.util.concurrent.atomic.AtomicBoolean

class KotlinAsyncLambdaTest {

  companion object {
    private val success = AtomicBoolean(false)
  }

  @Rule
  @JvmField
  var testWorkflowRule: SDKTestWorkflowRule = SDKTestWorkflowRule.newBuilder()
    .setWorkflowTypes(LambdaWorkflowImpl::class.java)
    .setWorkflowClientOptions(
      WorkflowClientOptions.newBuilder()
        .setDataConverter(DefaultDataConverter(JacksonJsonPayloadConverter(KotlinObjectMapperFactory.new())))
        .build()
    )
    .build()

  @WorkflowInterface
  interface Workflow {
    @WorkflowMethod
    fun execute()
  }

  class LambdaWorkflowImpl : Workflow {
    override fun execute() {
      val lambda = { success.set(true) }
      Assert.assertFalse(
        "This is just a regular lambda function, it's shouldn't be recognized as a method reference to a" +
          " Temporal async stub",
        AsyncInternal.isAsync(lambda)
      )

      Assert.assertFalse(
        "This is just a regular lambda function, it's shouldn't be recognized as a method reference to a" +
          " Temporal async stub",
        AsyncInternal.isAsync(FunctionWrappingUtil.temporalJavaFunctionalWrapper(lambda))
      )

      Async.procedure(lambda).get()
    }
  }

  @io.temporal.testing.internal.history.ExportHistory(
    HistoryReplayFactory::class, kotlinCompilerVersion = "1.9.24",
    kotlinCompilerArguments = ["-language-version", "1.5", "-module-name", "temporal-kotlin_test", "-Xopt-in=kotlin.RequiresOptIn"]
  )
  @Test
  fun asyncLambdaTest() {
    val client = testWorkflowRule.workflowClient
    val options = WorkflowOptions.newBuilder().setTaskQueue(testWorkflowRule.taskQueue).build()
    val workflowStub = client.newWorkflowStub(Workflow::class.java, options)
    workflowStub.execute()
    assertTrue(success.get())
  }

  class HistoryReplayFactory : io.temporal.testing.internal.history.ReplayFactory {
    override fun create(): io.temporal.testing.internal.history.ReplayFactory.Session {
      return io.temporal.testing.internal.history.ReplaySessions.withConfiguration(
        io.temporal.client.WorkflowClientOptions.newBuilder().setNamespace("UnitTest")
          .setDataConverter(DefaultDataConverter(JacksonJsonPayloadConverter(KotlinObjectMapperFactory.new()))).build(),
        io.temporal.worker.WorkerFactoryOptions.getDefaultInstance(),
        io.temporal.worker.WorkerOptions.getDefaultInstance(),
        io.temporal.worker.WorkflowImplementationOptions.getDefaultInstance(),
        LambdaWorkflowImpl::class.java
      )
    }
  }
}
