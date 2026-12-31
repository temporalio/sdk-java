package io.temporal.spring.boot.autoconfigure;

import com.google.common.base.MoreObjects;
import io.temporal.common.converter.DataConverter;
import io.temporal.common.interceptors.ScheduleClientInterceptor;
import io.temporal.common.interceptors.WorkerInterceptor;
import io.temporal.common.interceptors.WorkflowClientInterceptor;
import io.temporal.spring.boot.TemporalOptionsCustomizer;
import io.temporal.spring.boot.autoconfigure.properties.NonRootNamespaceProperties;
import io.temporal.spring.boot.autoconfigure.properties.TemporalProperties;
import java.lang.reflect.Method;
import java.util.*;
import java.util.Map.Entry;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import javax.annotation.Nullable;
import org.springframework.beans.factory.NoSuchBeanDefinitionException;
import org.springframework.beans.factory.NoUniqueBeanDefinitionException;
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.beans.factory.support.RootBeanDefinition;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.AnnotationAwareOrderComparator;

class AutoConfigurationUtils {

  @Nullable
  static DataConverter chooseDataConverter(
      List<DataConverter> dataConverters, DataConverter mainDataConverter) {
    DataConverter chosenDataConverter = null;
    if (dataConverters.size() == 1) {
      chosenDataConverter = dataConverters.get(0);
    } else if (dataConverters.size() > 1) {
      if (mainDataConverter != null) {
        chosenDataConverter = mainDataConverter;
      } else {
        throw new NoUniqueBeanDefinitionException(
            DataConverter.class,
            dataConverters.size(),
            "Several DataConverter beans found in the Spring context. "
                + "Explicitly name 'mainDataConverter' the one bean "
                + "that should be used by Temporal Spring Boot AutoConfiguration.");
      }
    } else {
      if (mainDataConverter != null) {
        chosenDataConverter = mainDataConverter;
      }
    }
    return chosenDataConverter;
  }

  @Nullable
  static DataConverter chooseDataConverter(
      Map<String, DataConverter> dataConverters,
      DataConverter mainDataConverter,
      TemporalProperties properties) {
    if (Objects.isNull(dataConverters) || dataConverters.isEmpty()) {
      return null;
    }
    List<NonRootNamespaceProperties> nonRootNamespaceProperties = properties.getNamespaces();
    if (Objects.isNull(nonRootNamespaceProperties) || nonRootNamespaceProperties.isEmpty()) {
      return chooseDataConverter(new ArrayList<>(dataConverters.values()), mainDataConverter);
    } else {
      List<DataConverter> dataConverterList = new ArrayList<>();
      List<String> nonRootBeanNames =
          nonRootNamespaceProperties.stream()
              .map(
                  ns ->
                      MoreObjects.firstNonNull(ns.getAlias(), ns.getNamespace())
                          + DataConverter.class.getSimpleName())
              .collect(Collectors.toList());
      for (Entry<String, DataConverter> dataConverterEntry : dataConverters.entrySet()) {
        String beanName = dataConverterEntry.getKey();
        DataConverter dataConverter = dataConverterEntry.getValue();
        if (beanName.equals("mainDataConverter")) {
          continue;
        }
        // Indicate its non-root namespace data converter, skip it
        if (nonRootBeanNames.contains(beanName)) {
          continue;
        }
        dataConverterList.add(dataConverter);
      }
      return chooseDataConverter(dataConverterList, mainDataConverter);
    }
  }

  @Nullable
  static List<WorkflowClientInterceptor> chooseWorkflowClientInterceptors(
      List<WorkflowClientInterceptor> workflowClientInterceptors, TemporalProperties properties) {
    return workflowClientInterceptors;
  }

  @Nullable
  static List<ScheduleClientInterceptor> chooseScheduleClientInterceptors(
      List<ScheduleClientInterceptor> scheduleClientInterceptor, TemporalProperties properties) {
    return scheduleClientInterceptor;
  }

  @Nullable
  static List<WorkerInterceptor> chooseWorkerInterceptors(
      List<WorkerInterceptor> workerInterceptor, TemporalProperties properties) {
    return workerInterceptor;
  }

  // Provide the same order metadata Spring supplies when injecting a List of beans.
  @Nullable
  private static Object[] beanOrderSources(
      ConfigurableListableBeanFactory beanFactory, String beanName, Object bean) {
    BeanDefinition definition;
    try {
      definition = beanFactory.getMergedBeanDefinition(beanName);
    } catch (NoSuchBeanDefinitionException e) {
      // Manually registered singletons may not have a bean definition.
      return null;
    }

    List<Object> sources = new ArrayList<>(3);
    // AbstractBeanDefinition.ORDER_ATTRIBUTE is only available starting in Spring Framework 6.2.
    Object order = definition.getAttribute("order");
    if (order != null) {
      if (!(order instanceof Integer)) {
        throw new IllegalStateException(
            "The 'order' attribute on bean '" + beanName + "' must be an Integer.");
      }
      sources.add((Ordered) () -> (Integer) order);
    }
    if (definition instanceof RootBeanDefinition) {
      RootBeanDefinition rootDefinition = (RootBeanDefinition) definition;
      Method factoryMethod = rootDefinition.getResolvedFactoryMethod();
      if (factoryMethod != null) {
        sources.add(factoryMethod);
      }
      Class<?> targetType = rootDefinition.getTargetType();
      if (targetType != null && targetType != bean.getClass()) {
        sources.add(targetType);
      }
    }
    return sources.toArray();
  }

  static <T> List<TemporalOptionsCustomizer<T>> chooseTemporalCustomizerBeans(
      ConfigurableListableBeanFactory beanFactory,
      Map<String, TemporalOptionsCustomizer<T>> customizerMap,
      Class<T> genericOptionsBuilderClass,
      TemporalProperties properties) {
    if (Objects.isNull(customizerMap) || customizerMap.isEmpty()) {
      return null;
    }
    List<NonRootNamespaceProperties> nonRootNamespaceProperties = properties.getNamespaces();
    Stream<Entry<String, TemporalOptionsCustomizer<T>>> customizerStream =
        customizerMap.entrySet().stream();
    if (!(Objects.isNull(nonRootNamespaceProperties) || nonRootNamespaceProperties.isEmpty())) {
      // Non-root namespace bean names, such as "nsWorkerFactoryCustomizer", "nsWorkerCustomizer"
      List<String> nonRootBeanNames =
          nonRootNamespaceProperties.stream()
              .map(
                  ns ->
                      temporalCustomizerBeanName(
                          MoreObjects.firstNonNull(ns.getAlias(), ns.getNamespace()),
                          genericOptionsBuilderClass))
              .collect(Collectors.toList());
      customizerStream =
          customizerStream.filter(entry -> !nonRootBeanNames.contains(entry.getKey()));
    }

    // Keep the filtered bean names for metadata lookup, but compare the beans themselves so that
    // Spring can distinguish PriorityOrdered from Ordered.
    Map<Object, String> beanNames = new IdentityHashMap<>();
    List<TemporalOptionsCustomizer<T>> customizers = new ArrayList<>();
    customizerStream.forEach(
        entry -> {
          TemporalOptionsCustomizer<T> customizer = entry.getValue();
          beanNames.put(customizer, entry.getKey());
          customizers.add(customizer);
        });
    customizers.sort(
        AnnotationAwareOrderComparator.INSTANCE.withSourceProvider(
            bean -> beanOrderSources(beanFactory, beanNames.get(bean), bean)));
    return customizers;
  }

  static String temporalCustomizerBeanName(String beanPrefix, Class<?> optionsBuilderClass) {
    String builderCanonicalName = optionsBuilderClass.getCanonicalName();
    String bindingCustomizerName = builderCanonicalName.replace("Options.Builder", "Customizer");
    bindingCustomizerName =
        bindingCustomizerName.substring(bindingCustomizerName.lastIndexOf(".") + 1);
    return beanPrefix + bindingCustomizerName;
  }

  /**
   * Filter out plugins that implement a higher-level plugin interface, as those are handled at that
   * higher level via propagation.
   *
   * <p>The plugin hierarchy is: WorkflowServiceStubsPlugin -> WorkflowClientPlugin -> WorkerPlugin.
   * A plugin implementing a higher-level interface will be registered at that level and propagate
   * down automatically, so it should not also be registered at lower levels.
   *
   * @param plugins the list of plugins to filter (may be null)
   * @param excludeTypes the plugin interfaces to exclude
   * @return the filtered list, or null if input was null or all plugins were filtered out
   */
  static <T> @Nullable List<T> filterPlugins(@Nullable List<T> plugins, Class<?>... excludeTypes) {
    if (plugins == null || plugins.isEmpty()) {
      return null;
    }
    List<T> filtered = new ArrayList<>();
    for (T plugin : plugins) {
      boolean excluded = false;
      for (Class<?> excludeType : excludeTypes) {
        if (excludeType.isInstance(plugin)) {
          excluded = true;
          break;
        }
      }
      if (!excluded) {
        filtered.add(plugin);
      }
    }
    return filtered.isEmpty() ? null : filtered;
  }

  /**
   * Sort plugins by @Order and @Priority annotations for consistent ordering.
   *
   * @param plugins the list of plugins to sort (may be null)
   * @return the sorted list, or null if input was null
   */
  static <T> @Nullable List<T> sortPlugins(@Nullable List<T> plugins) {
    if (plugins == null || plugins.isEmpty()) {
      return plugins;
    }
    List<T> sorted = new ArrayList<>(plugins);
    AnnotationAwareOrderComparator.sort(sorted);
    return sorted;
  }
}
