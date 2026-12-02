package io.temporal.spring.boot.autoconfigure;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;

import io.grpc.ManagedChannel;
import io.grpc.Server;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.inprocess.InProcessServerBuilder;
import io.grpc.stub.StreamObserver;
import io.temporal.api.workflowservice.v1.CountActivityExecutionsRequest;
import io.temporal.api.workflowservice.v1.CountActivityExecutionsResponse;
import io.temporal.api.workflowservice.v1.CountNexusOperationExecutionsRequest;
import io.temporal.api.workflowservice.v1.CountNexusOperationExecutionsResponse;
import io.temporal.api.workflowservice.v1.GetSystemInfoRequest;
import io.temporal.api.workflowservice.v1.GetSystemInfoResponse;
import io.temporal.api.workflowservice.v1.WorkflowServiceGrpc;
import io.temporal.client.ActivityClient;
import io.temporal.client.ActivityClientOptions;
import io.temporal.client.NexusClient;
import io.temporal.client.NexusClientOptions;
import io.temporal.serviceclient.WorkflowServiceStubsOptions;
import io.temporal.spring.boot.TemporalOptionsCustomizer;
import java.io.IOException;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;

class NonRootClientNamespaceTest {
  @Test
  void replacementBuildersDoNotChangeTheNamespaceOfOutgoingRequests() throws IOException {
    AtomicReference<String> activityNamespace = new AtomicReference<>();
    AtomicReference<String> nexusNamespace = new AtomicReference<>();
    String serverName = InProcessServerBuilder.generateName();
    Server server =
        InProcessServerBuilder.forName(serverName)
            .directExecutor()
            .addService(
                new WorkflowServiceGrpc.WorkflowServiceImplBase() {
                  @Override
                  public void getSystemInfo(
                      GetSystemInfoRequest request,
                      StreamObserver<GetSystemInfoResponse> response) {
                    response.onNext(GetSystemInfoResponse.getDefaultInstance());
                    response.onCompleted();
                  }

                  @Override
                  public void countActivityExecutions(
                      CountActivityExecutionsRequest request,
                      StreamObserver<CountActivityExecutionsResponse> response) {
                    activityNamespace.set(request.getNamespace());
                    response.onNext(CountActivityExecutionsResponse.getDefaultInstance());
                    response.onCompleted();
                  }

                  @Override
                  public void countNexusOperationExecutions(
                      CountNexusOperationExecutionsRequest request,
                      StreamObserver<CountNexusOperationExecutionsResponse> response) {
                    nexusNamespace.set(request.getNamespace());
                    response.onNext(CountNexusOperationExecutionsResponse.getDefaultInstance());
                    response.onCompleted();
                  }
                })
            .build()
            .start();
    ManagedChannel channel = InProcessChannelBuilder.forName(serverName).directExecutor().build();
    try {
      new ApplicationContextRunner()
          .withConfiguration(
              AutoConfigurations.of(
                  ServiceStubsAutoConfiguration.class,
                  RootNamespaceAutoConfiguration.class,
                  NonRootNamespaceAutoConfiguration.class))
          .withUserConfiguration(ClientCustomizers.class)
          .withBean(ManagedChannel.class, () -> channel)
          .withPropertyValues(
              "spring.temporal.connection.target=127.0.0.1:7233",
              "spring.temporal.start-workers=false",
              "spring.temporal.namespaces[0].namespace=applications",
              "spring.temporal.namespaces[0].alias=apps")
          .run(
              context -> {
                context.getBean("appsActivityClient", ActivityClient.class).countExecutions(null);
                context
                    .getBean("appsNexusClient", NexusClient.class)
                    .countNexusOperationExecutions(null);
                assertAll(
                    () -> assertEquals("applications", activityNamespace.get(), "ActivityClient"),
                    () -> assertEquals("applications", nexusNamespace.get(), "NexusClient"));
              });
    } finally {
      channel.shutdownNow();
      server.shutdownNow();
    }
  }

  static class ClientCustomizers {
    @Bean
    TemporalOptionsCustomizer<WorkflowServiceStubsOptions.Builder>
        appsWorkflowServiceStubsCustomizer(ManagedChannel channel) {
      return builder -> builder.setTarget(null).setChannel(channel);
    }

    @Bean
    TemporalOptionsCustomizer<ActivityClientOptions.Builder> appsActivityClientCustomizer() {
      return ignored -> ActivityClientOptions.newBuilder().setIdentity("activity-app");
    }

    @Bean
    TemporalOptionsCustomizer<NexusClientOptions.Builder> appsNexusClientCustomizer() {
      return ignored -> NexusClientOptions.newBuilder().setIdentity("nexus-app");
    }
  }
}
