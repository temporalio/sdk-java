package io.temporal.spring.boot.autoconfigure;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.temporal.client.WorkflowClient;
import io.temporal.common.converter.DataConverter;
import io.temporal.common.converter.DefaultDataConverter;
import io.temporal.spring.boot.TemporalOptionsCustomizer;
import io.temporal.worker.WorkflowImplementationOptions;
import io.temporal.worker.WorkflowImplementationOptions.Builder;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.test.context.ActiveProfiles;

@SpringBootTest(classes = MultiNamespaceTest.Configuration.class)
@ActiveProfiles(profiles = "multi-namespaces")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
public class MultiNamespaceTest {

  @Autowired ConfigurableApplicationContext applicationContext;

  @BeforeEach
  void setUp() {
    applicationContext.start();
  }

  @Test
  @Timeout(value = 10)
  public void shouldContainsNonRootRelatedBean() {
    Assertions.assertTrue(applicationContext.containsBean("nonRootBeanPostProcessor"));
    Assertions.assertTrue(applicationContext.containsBean("ns1NamespaceTemplate"));
    Assertions.assertTrue(applicationContext.containsBean("namespace2NamespaceTemplate"));
    Assertions.assertTrue(applicationContext.containsBean("ns1ClientTemplate"));
    Assertions.assertTrue(applicationContext.containsBean("namespace2ClientTemplate"));
    Assertions.assertTrue(applicationContext.containsBean("ns1WorkflowClient"));
    Assertions.assertTrue(applicationContext.containsBean("namespace2WorkflowClient"));
    Assertions.assertTrue(applicationContext.containsBean("ns1ScheduleClient"));
    Assertions.assertTrue(applicationContext.containsBean("namespace2ScheduleClient"));
    Assertions.assertTrue(applicationContext.containsBean("ns1ActivityClient"));
    Assertions.assertTrue(applicationContext.containsBean("namespace2ActivityClient"));
    Assertions.assertTrue(applicationContext.containsBean("ns1WorkerFactory"));
    Assertions.assertTrue(applicationContext.containsBean("namespace2WorkerFactory"));

    String builderCanonicalName = Builder.class.getCanonicalName();
    String bindingCustomizerName = builderCanonicalName.replace("Options.Builder", "Customizer");
    bindingCustomizerName =
        bindingCustomizerName.substring(bindingCustomizerName.lastIndexOf(".") + 1);

    Map<String, TemporalOptionsCustomizer> beansOfType =
        applicationContext.getBeansOfType(TemporalOptionsCustomizer.class);
    Set<String> beanNames = beansOfType.keySet();
    Assertions.assertEquals(3, beansOfType.size());
    Assertions.assertTrue(beanNames.contains("ns1" + bindingCustomizerName));
    Assertions.assertTrue(beanNames.contains("namespace2" + bindingCustomizerName));
  }

  @Test
  @Timeout(value = 10)
  public void testMainDataConverterUsedWhenNonRootNamespaceHasOwnConverter() {
    new ApplicationContextRunner()
        .withConfiguration(
            AutoConfigurations.of(
                TestServerAutoConfiguration.class,
                ServiceStubsAutoConfiguration.class,
                RootNamespaceAutoConfiguration.class,
                NonRootNamespaceAutoConfiguration.class))
        .withUserConfiguration(DataConverterConfig.class)
        .withPropertyValues(
            "spring.temporal.connection.target=local",
            "spring.temporal.namespace=root",
            "spring.temporal.start-workers=false",
            "spring.temporal.namespaces[0].namespace=partner",
            "spring.temporal.namespaces[0].alias=assign")
        .run(
            context -> {
              assertThat(context).hasNotFailed();

              WorkflowClient rootClient =
                  context.getBean("temporalWorkflowClient", WorkflowClient.class);
              WorkflowClient assignClient =
                  context.getBean("assignWorkflowClient", WorkflowClient.class);

              DataConverter expectedMain =
                  context.getBean("mainDataConverter", DataConverter.class);
              DataConverter expectedAssign =
                  context.getBean("assignDataConverter", DataConverter.class);

              // Fails before the fix (returns GlobalDataConverter.get() instead of expectedMain)
              assertSame(expectedMain, rootClient.getOptions().getDataConverter());
              // Passes both before and after
              assertSame(expectedAssign, assignClient.getOptions().getDataConverter());
            });
  }

  public static class DataConverterConfig {

    @Bean(name = "mainDataConverter")
    public DataConverter mainDataConverter() {
      return DefaultDataConverter.newDefaultInstance();
    }

    @Bean(name = "assignDataConverter")
    public DataConverter assignDataConverter() {
      return DefaultDataConverter.newDefaultInstance();
    }
  }

  @EnableAutoConfiguration
  public static class Configuration {

    @Bean
    public TemporalOptionsCustomizer<WorkflowImplementationOptions.Builder>
        workflowImplementationCustomizer() {
      return getReturningMock();
    }

    @Bean
    public TemporalOptionsCustomizer<WorkflowImplementationOptions.Builder>
        ns1WorkflowImplementationCustomizer() {
      return getReturningMock();
    }

    @Bean
    public TemporalOptionsCustomizer<WorkflowImplementationOptions.Builder>
        namespace2WorkflowImplementationCustomizer() {
      return getReturningMock();
    }

    @SuppressWarnings("unchecked")
    private <T> TemporalOptionsCustomizer<T> getReturningMock() {
      return when(mock(TemporalOptionsCustomizer.class).customize(any()))
          .thenAnswer(invocation -> invocation.getArgument(0))
          .getMock();
    }
  }
}
