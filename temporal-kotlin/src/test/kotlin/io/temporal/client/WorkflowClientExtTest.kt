
package io.temporal.client

import io.temporal.common.converter.DefaultDataConverter
import io.temporal.common.converter.JacksonJsonPayloadConverter
import io.temporal.common.converter.KotlinObjectMapperFactory
import io.temporal.testing.internal.SDKTestWorkflowRule
import io.temporal.workflow.SignalMethod
import io.temporal.workflow.Workflow
import io.temporal.workflow.WorkflowInterface
import io.temporal.workflow.WorkflowMethod
import org.junit.Assert
import org.junit.Rule
import org.junit.Test
import java.time.Duration

class WorkflowClientExtTest {

  @Rule
  @JvmField
  val testWorkflowRule = SDKTestWorkflowRule.newBuilder()
    .setWorkflowTypes(TestWorkflowImpl::class.java)
    .setWorkflowClientOptions(
      WorkflowClientOptions {
        setDataConverter(DefaultDataConverter(JacksonJsonPayloadConverter(KotlinObjectMapperFactory.new())))
      }
    )
    .build()

  @io.temporal.testing.internal.history.ExportHistory(
    HistoryReplayFactory::class, kotlinCompilerVersion = "1.9.24",
    kotlinCompilerArguments = ["-language-version", "1.5", "-module-name", "temporal-kotlin_test", "-Xopt-in=kotlin.RequiresOptIn"]
  )
  @Test
  fun `signalWithStart extension should work the same as the original method`() {
    val workflowClient = testWorkflowRule.workflowClient

    val typedStub = workflowClient.newWorkflowStub<TestWorkflow> {
      setWorkflowId("1")
      setTaskQueue(testWorkflowRule.taskQueue)
    }
    workflowClient.signalWithStart {
      add { typedStub.start(Duration.ofSeconds(3)) }
      add { typedStub.collectString("v1") }
    }

    testWorkflowRule.testEnvironment.sleep(Duration.ofSeconds(1))

    val typedStub2 = workflowClient.newWorkflowStub<TestWorkflow> {
      setWorkflowId("1")
      setTaskQueue(testWorkflowRule.taskQueue)
    }
    workflowClient.signalWithStart {
      add { typedStub2.start(Duration.ofSeconds(5)) }
      add { typedStub2.collectString("v2") }
    }

    val untypedStub = WorkflowStub.fromTyped(typedStub)

    Assert.assertEquals(listOf("v1", "v2"), untypedStub.getResult<List<String>>())
  }

  @WorkflowInterface
  interface TestWorkflow {
    @WorkflowMethod
    fun start(waitDuration: Duration): List<String>

    @SignalMethod
    fun collectString(arg: String)
  }

  class TestWorkflowImpl : TestWorkflow {
    private val strings = mutableListOf<String>()

    override fun start(waitDuration: Duration): List<String> {
      Workflow.sleep(waitDuration)
      return strings
    }

    override fun collectString(arg: String) {
      strings += arg
    }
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
