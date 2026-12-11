package io.temporal.spring.boot.autoconfigure;

import com.google.common.base.MoreObjects;
import com.uber.m3.tally.Scope;
import io.opentracing.Tracer;
import io.temporal.client.ActivityClient;
import io.temporal.client.ActivityClientOptions;
import io.temporal.client.NexusClient;
import io.temporal.client.NexusClientOptions;
import io.temporal.client.WorkflowClient;
import io.temporal.client.WorkflowClientOptions;
import io.temporal.client.WorkflowClientPlugin;
import io.temporal.client.schedules.ScheduleClient;
import io.temporal.client.schedules.ScheduleClientOptions;
import io.temporal.client.schedules.ScheduleClientPlugin;
import io.temporal.common.converter.DataConverter;
import io.temporal.serviceclient.WorkflowServiceStubs;
import io.temporal.serviceclient.WorkflowServiceStubsOptions;
import io.temporal.serviceclient.WorkflowServiceStubsPlugin;
import io.temporal.spring.boot.TemporalOptionsCustomizer;
import io.temporal.spring.boot.autoconfigure.internal.WorkerFactoryLifecycle;
import io.temporal.spring.boot.autoconfigure.properties.ConnectionProperties;
import io.temporal.spring.boot.autoconfigure.properties.NonRootNamespaceProperties;
import io.temporal.spring.boot.autoconfigure.properties.TemporalProperties;
import io.temporal.spring.boot.autoconfigure.template.ClientTemplate;
import io.temporal.spring.boot.autoconfigure.template.NamespaceTemplate;
import io.temporal.spring.boot.autoconfigure.template.NonRootNamespaceTemplate;
import io.temporal.spring.boot.autoconfigure.template.ServiceStubsTemplate;
import io.temporal.spring.boot.autoconfigure.template.TestWorkflowEnvironmentAdapter;
import io.temporal.spring.boot.autoconfigure.template.WorkersTemplate;
import io.temporal.worker.WorkerFactory;
import io.temporal.worker.WorkerFactoryOptions.Builder;
import io.temporal.worker.WorkerOptions;
import io.temporal.worker.WorkerPlugin;
import io.temporal.worker.WorkflowImplementationOptions;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.function.BiFunction;
import java.util.stream.Collectors;
import javax.annotation.Nonnull;
import javax.annotation.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.BeansException;
import org.springframework.beans.factory.BeanFactory;
import org.springframework.beans.factory.BeanFactoryAware;
import org.springframework.beans.factory.BeanNotOfRequiredTypeException;
import org.springframework.beans.factory.NoSuchBeanDefinitionException;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.beans.factory.support.DefaultSingletonBeanRegistry;

public class NonRootBeanPostProcessor implements BeanPostProcessor, BeanFactoryAware {

  private static final Logger log = LoggerFactory.getLogger(NonRootBeanPostProcessor.class);

  private ConfigurableListableBeanFactory beanFactory;

  private final @Nonnull TemporalProperties temporalProperties;
  private final @Nullable List<NonRootNamespaceProperties> namespaceProperties;
  private @Nullable Tracer tracer;
  private @Nullable TestWorkflowEnvironmentAdapter testWorkflowEnvironment;
  private @Nullable Scope metricsScope;
  private @Nullable List<WorkflowServiceStubsPlugin> serviceStubsPlugins;
  private @Nullable List<WorkflowClientPlugin> workflowClientPlugins;
  private @Nullable List<ScheduleClientPlugin> scheduleClientPlugins;
  private @Nullable List<WorkerPlugin> workerPlugins;

  public NonRootBeanPostProcessor(@Nonnull TemporalProperties temporalProperties) {
    this.temporalProperties = temporalProperties;
    this.namespaceProperties = temporalProperties.getNamespaces();
  }

  @Override
  public Object postProcessAfterInitialization(@Nonnull Object bean, @Nonnull String beanName)
      throws BeansException {
    if (bean instanceof NamespaceTemplate && beanName.equals("temporalRootNamespaceTemplate")) {
      if (namespaceProperties != null) {
        // If there are non-root namespaces, we need to inject beans for each of them. Look
        // up the bean manually instead of using @Autowired to avoid circular dependencies or
        // causing the dependency to
        // get initialized to early and skip post-processing.
        //
        // Note: We don't use @Lazy here because these dependencies are optional and @Lazy doesn't
        // interact well with
        // optional dependencies.
        metricsScope = findBean("temporalMetricsScope", Scope.class);
        tracer = findBean(Tracer.class);
        // Prefer resolving by type; fall back to the correctly named adapter bean
        testWorkflowEnvironment = findBean(TestWorkflowEnvironmentAdapter.class);
        if (testWorkflowEnvironment == null) {
          testWorkflowEnvironment =
              findBean(
                  "temporalTestWorkflowEnvironmentAdapter", TestWorkflowEnvironmentAdapter.class);
        }
        // Collect all plugin types
        serviceStubsPlugins = findAllBeans(WorkflowServiceStubsPlugin.class);
        // Filter plugins so each is only registered at its highest applicable level
        workflowClientPlugins =
            AutoConfigurationUtils.filterPlugins(
                findAllBeans(WorkflowClientPlugin.class), WorkflowServiceStubsPlugin.class);
        scheduleClientPlugins =
            AutoConfigurationUtils.filterPlugins(
                findAllBeans(ScheduleClientPlugin.class), WorkflowServiceStubsPlugin.class);
        workerPlugins =
            AutoConfigurationUtils.filterPlugins(
                findAllBeans(WorkerPlugin.class),
                WorkflowServiceStubsPlugin.class,
                WorkflowClientPlugin.class);
        namespaceProperties.forEach(this::injectBeanByNonRootNamespace);
      }
    }
    return bean;
  }

  private void injectBeanByNonRootNamespace(NonRootNamespaceProperties ns) {
    String namespace = ns.getNamespace();
    String beanPrefix = MoreObjects.firstNonNull(ns.getAlias(), namespace);
    DataConverter dataConverterByNamespace = findBeanByNamespace(beanPrefix, DataConverter.class);

    // found regarding namespace customizer bean, it can be optional
    List<TemporalOptionsCustomizer<Builder>> workFactoryCustomizers =
        findBeanByNameSpaceForTemporalCustomizer(beanPrefix, Builder.class);
    List<TemporalOptionsCustomizer<WorkflowServiceStubsOptions.Builder>>
        workflowServiceStubsCustomizers =
            findBeanByNameSpaceForTemporalCustomizer(
                beanPrefix, WorkflowServiceStubsOptions.Builder.class);
    List<TemporalOptionsCustomizer<WorkerOptions.Builder>> workerCustomizers =
        findBeanByNameSpaceForTemporalCustomizer(beanPrefix, WorkerOptions.Builder.class);
    List<TemporalOptionsCustomizer<WorkflowClientOptions.Builder>> workflowClientCustomizers =
        findNamespaceBoundClientCustomizers(
            beanPrefix,
            namespace,
            WorkflowClientOptions.Builder.class,
            WorkflowClientOptions.Builder::setNamespace);
    List<TemporalOptionsCustomizer<ScheduleClientOptions.Builder>> scheduleClientCustomizers =
        findBeanByNameSpaceForTemporalCustomizer(beanPrefix, ScheduleClientOptions.Builder.class);
    List<TemporalOptionsCustomizer<ActivityClientOptions.Builder>> activityClientCustomizers =
        findNamespaceBoundClientCustomizers(
            beanPrefix,
            namespace,
            ActivityClientOptions.Builder.class,
            ActivityClientOptions.Builder::setNamespace);
    List<TemporalOptionsCustomizer<NexusClientOptions.Builder>> nexusClientCustomizers =
        findNamespaceBoundClientCustomizers(
            beanPrefix,
            namespace,
            NexusClientOptions.Builder.class,
            NexusClientOptions.Builder::setNamespace);
    List<TemporalOptionsCustomizer<WorkflowImplementationOptions.Builder>>
        workflowImplementationCustomizers =
            findBeanByNameSpaceForTemporalCustomizer(
                beanPrefix, WorkflowImplementationOptions.Builder.class);

    // it not set namespace connection properties, use root connection properties
    ConnectionProperties connectionProperties =
        MoreObjects.firstNonNull(ns.getConnection(), temporalProperties.getConnection());
    ServiceStubsTemplate serviceStubsTemplate =
        new ServiceStubsTemplate(
            connectionProperties,
            metricsScope,
            testWorkflowEnvironment,
            workflowServiceStubsCustomizers,
            serviceStubsPlugins);
    WorkflowServiceStubs workflowServiceStubs = serviceStubsTemplate.getWorkflowServiceStubs();

    NonRootNamespaceTemplate namespaceTemplate =
        new NonRootNamespaceTemplate(
            beanFactory,
            ns,
            workflowServiceStubs,
            dataConverterByNamespace,
            null, // Currently interceptors are not supported in non-root namespace
            null,
            null,
            tracer,
            testWorkflowEnvironment,
            workFactoryCustomizers,
            workerCustomizers,
            workflowClientCustomizers,
            scheduleClientCustomizers,
            workflowImplementationCustomizers,
            workflowClientPlugins,
            scheduleClientPlugins,
            workerPlugins,
            null,
            activityClientCustomizers,
            null,
            nexusClientCustomizers);

    ClientTemplate clientTemplate = namespaceTemplate.getClientTemplate();
    WorkflowClient workflowClient = clientTemplate.getWorkflowClient();
    ScheduleClient scheduleClient = clientTemplate.getScheduleClient();
    ActivityClient activityClient = clientTemplate.getActivityClient();
    NexusClient nexusClient = clientTemplate.getNexusClient();
    WorkersTemplate workersTemplate = namespaceTemplate.getWorkersTemplate();
    WorkerFactory workerFactory = workersTemplate.getWorkerFactory();

    // register beans by namespace
    beanFactory.registerSingleton(
        beanPrefix + ServiceStubsTemplate.class.getSimpleName(), serviceStubsTemplate);
    beanFactory.registerSingleton(
        beanPrefix + WorkflowServiceStubs.class.getSimpleName(), workflowServiceStubs);
    beanFactory.registerSingleton(
        beanPrefix + NamespaceTemplate.class.getSimpleName(), namespaceTemplate);
    beanFactory.registerSingleton(
        beanPrefix + ClientTemplate.class.getSimpleName(), namespaceTemplate.getClientTemplate());
    beanFactory.registerSingleton(
        beanPrefix + WorkersTemplate.class.getSimpleName(), workersTemplate);
    beanFactory.registerSingleton(
        beanPrefix + WorkflowClient.class.getSimpleName(), workflowClient);
    beanFactory.registerSingleton(
        beanPrefix + ScheduleClient.class.getSimpleName(), scheduleClient);
    beanFactory.registerSingleton(
        beanPrefix + ActivityClient.class.getSimpleName(), activityClient);
    beanFactory.registerSingleton(beanPrefix + NexusClient.class.getSimpleName(), nexusClient);
    beanFactory.registerSingleton(beanPrefix + WorkerFactory.class.getSimpleName(), workerFactory);
    String lifecycleBeanName = beanPrefix + WorkerFactoryLifecycle.class.getSimpleName();
    WorkerFactoryLifecycle lifecycle = new WorkerFactoryLifecycle(workerFactory);
    beanFactory.registerSingleton(lifecycleBeanName, lifecycle);
    // Manually registered singletons do not automatically receive destruction callbacks.
    // Register cleanup immediately, including for refresh failures before lifecycle processing.
    ((DefaultSingletonBeanRegistry) beanFactory)
        .registerDisposableBean(lifecycleBeanName, lifecycle);
  }

  @Override
  public void setBeanFactory(BeanFactory beanFactory) throws BeansException {
    this.beanFactory = (ConfigurableListableBeanFactory) beanFactory;
  }

  private <T> T findBeanByNamespace(String beanPrefix, Class<T> clazz) {
    try {
      return beanFactory.getBean(beanPrefix + clazz.getSimpleName(), clazz);
    } catch (NoSuchBeanDefinitionException ignore) {
      // Made non-namespace bean optional
    }
    return null;
  }

  private <T> @Nullable T findBean(Class<T> clazz) {
    try {
      return beanFactory.getBean(clazz);
    } catch (NoSuchBeanDefinitionException | BeanNotOfRequiredTypeException ignore) {
      // Ignore if the bean is not found or not of the required type
    }
    return null;
  }

  private <T> @Nullable T findBean(String beanName, Class<T> clazz) {
    try {
      return beanFactory.getBean(beanName, clazz);
    } catch (NoSuchBeanDefinitionException | BeanNotOfRequiredTypeException ignore) {
      // Ignore if the bean is not found or not of the required type
    }
    return null;
  }

  private <T> @Nullable List<T> findAllBeans(Class<T> clazz) {
    try {
      List<T> beans = new ArrayList<>(beanFactory.getBeansOfType(clazz).values());
      return AutoConfigurationUtils.sortPlugins(beans);
    } catch (NoSuchBeanDefinitionException ignore) {
      // No beans of this type defined - this is expected for optional plugins
    }
    return null;
  }

  private <T> @Nullable List<TemporalOptionsCustomizer<T>> findNamespaceBoundClientCustomizers(
      String beanPrefix,
      String namespace,
      Class<T> builderClass,
      BiFunction<T, String, T> setNamespace) {
    List<TemporalOptionsCustomizer<T>> customizers =
        findBeanByNameSpaceForTemporalCustomizer(beanPrefix, builderClass);
    if (customizers == null) {
      return null;
    }

    // A customizer can return a new builder that no longer has the configured namespace.
    return customizers.stream()
        .<TemporalOptionsCustomizer<T>>map(
            customizer -> options -> setNamespace.apply(customizer.customize(options), namespace))
        .collect(Collectors.toList());
  }

  private <T> List<TemporalOptionsCustomizer<T>> findBeanByNameSpaceForTemporalCustomizer(
      String beanPrefix, Class<T> genericOptionsBuilderClass) {
    String beanName =
        AutoConfigurationUtils.temporalCustomizerBeanName(beanPrefix, genericOptionsBuilderClass);
    try {
      // TODO(https://github.com/temporalio/sdk-java/issues/2638): Support multiple customizers in
      // the non root namespace
      TemporalOptionsCustomizer<T> genericOptionsCustomizer =
          beanFactory.getBean(beanName, TemporalOptionsCustomizer.class);
      return Collections.singletonList(genericOptionsCustomizer);
    } catch (BeansException e) {
      log.warn("No TemporalOptionsCustomizer found for {}. ", beanName);
      if (genericOptionsBuilderClass.isAssignableFrom(Builder.class)) {
        log.debug(
            "No TemporalOptionsCustomizer found for {}. \n You can add Customizer bean to do by namespace customization. \n "
                + "Note: bean name should start with namespace name and end with Customizer, and the middle part should be the customizer "
                + "target class name. \n "
                + "Example: @Bean(\"nsWorkerFactoryCustomizer\") is a customizer bean for WorkerFactory via "
                + "TemporalOptionsCustomizer<WorkerFactoryOptions.Builder>",
            genericOptionsBuilderClass.getSimpleName());
      }
      return null;
    }
  }
}
