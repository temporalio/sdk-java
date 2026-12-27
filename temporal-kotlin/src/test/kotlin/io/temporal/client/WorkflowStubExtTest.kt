package io.temporal.client

import io.temporal.common.converter.DefaultDataConverter
import io.temporal.common.converter.JacksonJsonPayloadConverter
import io.temporal.common.converter.KotlinObjectMapperFactory
import io.temporal.testing.internal.SDKTestWorkflowRule
import io.temporal.workflow.WorkflowInterface
import io.temporal.workflow.WorkflowMethod
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class WorkflowStubExtTest {

  @Rule
  @JvmField
  val testWorkflowRule: SDKTestWorkflowRule = SDKTestWorkflowRule.newBuilder()
    .setWorkflowTypes(TestWorkflowImpl::class.java)
    .setWorkflowClientOptions(
      WorkflowClientOptions {
        setDataConverter(DefaultDataConverter(JacksonJsonPayloadConverter(KotlinObjectMapperFactory.new())))
      }
    )
    .build()

  @WorkflowInterface
  interface TestWorkflow {
    @WorkflowMethod
    fun execute(input: String): String
  }

  class TestWorkflowImpl : TestWorkflow {
    override fun execute(input: String) = "result:$input"
  }

  @io.temporal.testing.internal.history.ExportHistory(
    HistoryReplayFactory::class, kotlinCompilerVersion = "1.9.24",
    kotlinCompilerArguments = ["-language-version", "1.5", "-module-name", "temporal-kotlin_test", "-Xopt-in=kotlin.RequiresOptIn"]
  )
  @Test
  fun `getResult reified extension should return typed result`() {
    val client = testWorkflowRule.workflowClient
    val stub = client.newUntypedWorkflowStub(
      "TestWorkflow",
      WorkflowOptions { setTaskQueue(testWorkflowRule.taskQueue) }
    )
    stub.start("hello")
    assertEquals("result:hello", stub.getResult<String>())
  }

  @io.temporal.testing.internal.history.ExportHistory(
    HistoryReplayFactory::class, kotlinCompilerVersion = "1.9.24",
    kotlinCompilerArguments = ["-language-version", "1.5", "-module-name", "temporal-kotlin_test", "-Xopt-in=kotlin.RequiresOptIn"]
  )
  @Test
  fun `getResultAsync reified extension should return typed result via CompletableFuture`() {
    val client = testWorkflowRule.workflowClient
    val stub = client.newUntypedWorkflowStub(
      "TestWorkflow",
      WorkflowOptions { setTaskQueue(testWorkflowRule.taskQueue) }
    )
    stub.start("async")
    assertEquals("result:async", stub.getResultAsync<String>().get())
  }

  class HistoryReplayFactory : io.temporal.testing.internal.history.ReplayFactory {
    override fun create(): io.temporal.testing.internal.history.ReplayFactory.Session {
      return io.temporal.testing.internal.history.ReplaySessions.withConfiguration(
        io.temporal.client.WorkflowClientOptions.newBuilder().setNamespace("UnitTest")
          .setDataConverter(DefaultDataConverter(JacksonJsonPayloadConverter(KotlinObjectMapperFactory.new()))).build(),
        io.temporal.worker.WorkerFactoryOptions.getDefaultInstance(),
        io.temporal.worker.WorkerOptions.getDefaultInstance(),
        io.temporal.worker.WorkflowImplementationOptions.getDefaultInstance(),
        TestWorkflowImpl::class.java
      )
    }
  }
}
