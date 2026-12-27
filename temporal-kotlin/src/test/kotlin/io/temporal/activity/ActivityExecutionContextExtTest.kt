
package io.temporal.activity

import io.temporal.client.WorkflowClientOptions
import io.temporal.client.newWorkflowStub
import io.temporal.common.converter.DefaultDataConverter
import io.temporal.common.converter.JacksonJsonPayloadConverter
import io.temporal.common.converter.KotlinObjectMapperFactory
import io.temporal.testing.internal.SDKTestWorkflowRule
import io.temporal.workflow.Workflow
import io.temporal.workflow.WorkflowInterface
import io.temporal.workflow.WorkflowMethod
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import java.time.Duration

class ActivityExecutionContextExtTest {

  @Rule
  @JvmField
  var testWorkflowRule = SDKTestWorkflowRule.newBuilder()
    .setWorkflowTypes(TestWorkflowImpl::class.java)
    .setActivityImplementations(TestActivityForHeartbeatDetails())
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
  fun `getHeartbeatDetailsOrNull should correctly deserialize generic activity heartbeat details`() {
    val workflowStub = testWorkflowRule.workflowClient.newWorkflowStub<TestWorkflow> {
      setTaskQueue(testWorkflowRule.taskQueue)
    }
    workflowStub.run()
  }

  @WorkflowInterface
  interface TestWorkflow {
    @WorkflowMethod
    fun run()
  }

  class TestWorkflowImpl : TestWorkflow {
    override fun run() {
      val activityOptions = ActivityOptions {
        setStartToCloseTimeout(Duration.ofMinutes(1))
        setRetryOptions {
          setMaximumAttempts(2)
        }
      }
      val activity = Workflow.newActivityStub(TestActivity::class.java, activityOptions)
      activity.run()
    }
  }

  @ActivityInterface
  interface TestActivity {
    fun run()
  }

  class TestActivityForHeartbeatDetails : TestActivity {

    override fun run() {
      val context = Activity.getExecutionContext()
      val heartbeatDetails = context.getHeartbeatDetailsOrNull<HeartbeatDetails<List<Long>>>()
      if (context.info.attempt == 1) {
        assertNull(heartbeatDetails)
        context.heartbeat(HEARTBEAT_DETAILS)
        throw RuntimeException()
      } else {
        assertEquals(HEARTBEAT_DETAILS, heartbeatDetails)
      }
    }

    companion object {
      private val HEARTBEAT_DETAILS = HeartbeatDetails<List<Long>>("test", listOf(1, 2))
    }
  }

  private data class HeartbeatDetails<T>(
    val id: String,
    val value: T
  )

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
