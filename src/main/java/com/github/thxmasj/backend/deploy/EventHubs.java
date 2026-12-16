package com.github.thxmasj.backend.deploy;

import com.pulumi.azurenative.eventhub.EventHub;
import com.pulumi.azurenative.eventhub.EventHubArgs;
import com.pulumi.azurenative.eventhub.Namespace;
import com.pulumi.azurenative.eventhub.NamespaceArgs;
import com.pulumi.azurenative.eventhub.enums.SkuName;
import com.pulumi.azurenative.eventhub.enums.SkuTier;
import com.pulumi.azurenative.eventhub.enums.TlsVersion;
import com.pulumi.azurenative.eventhub.inputs.SkuArgs;
import com.pulumi.azurenative.resources.ResourceGroup;
import com.pulumi.azurenative.resources.ResourceGroupArgs;
import com.pulumi.core.Output;
import com.pulumi.resources.ComponentResource;
import com.pulumi.resources.ComponentResourceOptions;
import com.pulumi.resources.CustomResourceOptions;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/// An Event Hubs namespace with event hubs, which applications produce records to and consume records from with the
/// Kafka protocol, the event hubs being the topics. It is in a resource group of its own, so that the applications
/// using it, deployed as a [FunctionsApp] each, may be deployed and destroyed independently of it.
///
/// The namespace is of the Standard tier, the lowest with the Kafka endpoint, with one throughput unit. A
/// [FunctionsApp] connects to it with [KafkaConnection], given its [#namespaceId()].
public final class EventHubs extends ComponentResource {

  private static final Pattern NAMESPACE_ID = Pattern.compile(
      "/subscriptions/[^/]+/resourceGroups/([^/]+)/providers/Microsoft\\.EventHub/namespaces/([^/]+)",
      Pattern.CASE_INSENSITIVE);

  private final Output<String> namespaceId;

  /// @param name the name the resources are named after: lower case letters, digits and hyphens
  /// @param eventHubs the names of the event hubs, the topics to Kafka
  /// @param partitionCount the number of partitions of each event hub, which the Standard tier can't change later
  public EventHubs(String name, List<String> eventHubs, int partitionCount, ComponentResourceOptions options) {
    super("tits:azure:EventHubs", name, options);
    if (!name.matches("[a-z][a-z0-9-]{0,39}"))
      throw new IllegalArgumentException("Name must be lower case letters, digits and hyphens, but is " + name);
    if (partitionCount < 1 || partitionCount > 32)
      throw new IllegalArgumentException("The Standard tier has 1 to 32 partitions, not " + partitionCount);
    for (String eventHub : eventHubs)
      if (!eventHub.matches("[A-Za-z0-9]([A-Za-z0-9._-]{0,254}[A-Za-z0-9])?"))
        throw new IllegalArgumentException("Not a name of an event hub: " + eventHub);

    var child = CustomResourceOptions.builder().parent(this).build();
    var group = new ResourceGroup(name, ResourceGroupArgs.Empty, child);
    // Pulumi adds a random suffix to the name, which must be globally unique, as it is the first label of the host name
    var namespace = new Namespace(name, NamespaceArgs.builder()
        .resourceGroupName(group.name())
        .sku(SkuArgs.builder().name(SkuName.Standard).tier(SkuTier.Standard).capacity(1).build())
        .minimumTlsVersion(TlsVersion._1_2)
        .build(), child);
    for (String eventHub : eventHubs)
      new EventHub(name + "-" + eventHub, EventHubArgs.builder()
          .resourceGroupName(group.name())
          .namespaceName(namespace.name())
          .eventHubName(eventHub)
          .partitionCount((double) partitionCount)
          .build(), child);

    this.namespaceId = namespace.id();
    registerOutputs(Map.of("namespaceId", namespaceId));
  }

  /// The resource id of the namespace, which a [KafkaConnection] takes, also in a stack of its own
  public Output<String> namespaceId() {
    return namespaceId;
  }

  /// The resource group of the namespace with the given resource id
  static String resourceGroup(String namespaceId) {
    return parse(namespaceId).group(1);
  }

  /// The name of the namespace with the given resource id
  static String namespaceName(String namespaceId) {
    return parse(namespaceId).group(2);
  }

  /// The Kafka endpoint of the namespace with the given name
  static String bootstrapServers(String namespaceName) {
    return namespaceName + ".servicebus.windows.net:9093";
  }

  /// The `sasl.jaas.config` of a Kafka client authenticating to Event Hubs with a connection string
  static String saslJaasConfig(String connectionString) {
    return "org.apache.kafka.common.security.plain.PlainLoginModule required username=\"$ConnectionString\" password=\""
        + connectionString.replace("\\", "\\\\").replace("\"", "\\\"") + "\";";
  }

  private static Matcher parse(String namespaceId) {
    Matcher matcher = NAMESPACE_ID.matcher(namespaceId);
    if (!matcher.matches())
      throw new IllegalArgumentException("Not the resource id of an Event Hubs namespace: " + namespaceId);
    return matcher;
  }

}
