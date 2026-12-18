package com.github.thxmasj.backend.deploy;

import com.pulumi.azurenative.eventhub.EventhubFunctions;
import com.pulumi.azurenative.eventhub.NamespaceAuthorizationRule;
import com.pulumi.azurenative.eventhub.NamespaceAuthorizationRuleArgs;
import com.pulumi.azurenative.eventhub.enums.AccessRights;
import com.pulumi.azurenative.eventhub.inputs.ListNamespaceKeysArgs;
import com.pulumi.azurenative.eventhub.outputs.ListNamespaceKeysResult;
import com.pulumi.core.Either;
import com.pulumi.core.Output;
import com.pulumi.resources.ComponentResource;
import com.pulumi.resources.ComponentResourceOptions;
import com.pulumi.resources.CustomResourceOptions;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/// An application's access to an Event Hubs namespace with the Kafka protocol, for its own Kafka clients, such as the
/// producer of the Kafka outbox, and for the Kafka triggers of its function app, see [KafkaTrigger]. The namespace may
/// be of another stack, see [EventHubs#namespaceId()].
///
/// The application gets an authorization rule of its own on the namespace, which may send and listen, so that its key
/// can be revoked without affecting other applications. Its clients authenticate with SASL `PLAIN` and the rule's
/// connection string. The application gets the settings in environment variables of its own choosing, through
/// [FunctionsAppArgs.Environment#secrets()].
public final class EventHubsAccess extends ComponentResource {

  private static final Pattern NAMESPACE_ID = Pattern.compile(
      "/subscriptions/[^/]+/resourceGroups/([^/]+)/providers/Microsoft\\.EventHub/namespaces/([^/]+)",
      Pattern.CASE_INSENSITIVE);

  private final Output<String> bootstrapServers;
  private final Output<String> connectionString;
  private final Output<DiagramModel.EventHubsAccess> diagram;

  /// @param name the name of the authorization rule, the application's name
  /// @param namespaceId the resource id of the namespace
  public EventHubsAccess(String name, Output<String> namespaceId, ComponentResourceOptions options) {
    super("tits:azure:EventHubsAccess", name, options);
    Output<String> group = namespaceId.applyValue(EventHubsAccess::resourceGroup);
    Output<String> namespace = namespaceId.applyValue(EventHubsAccess::namespaceName);
    var rule = new NamespaceAuthorizationRule(name, NamespaceAuthorizationRuleArgs.builder()
        .resourceGroupName(group)
        .namespaceName(namespace)
        .authorizationRuleName(name)
        .rights(List.of(Either.ofRight(AccessRights.Send), Either.ofRight(AccessRights.Listen)))
        .build(), CustomResourceOptions.builder().parent(this).build());
    this.bootstrapServers = namespace.applyValue(EventHubsAccess::bootstrapServers);
    this.connectionString = EventhubFunctions.listNamespaceKeys(ListNamespaceKeysArgs.builder()
            .resourceGroupName(group)
            .namespaceName(namespace)
            .authorizationRuleName(rule.name())
            .build())
        .applyValue(ListNamespaceKeysResult::primaryConnectionString)
        .asSecret();
    this.diagram = namespaceId.applyValue(id -> new DiagramModel.EventHubsAccess(name, id));
    registerOutputs(Map.of("bootstrapServers", bootstrapServers));
  }

  /// The Kafka endpoint of the namespace, the `bootstrap.servers` of the clients
  public Output<String> bootstrapServers() {
    return bootstrapServers;
  }

  /// The connection string of the application's authorization rule, which is secret
  public Output<String> connectionString() {
    return connectionString;
  }

  /// The `sasl.jaas.config` of the clients, with the connection string as the password, which is secret
  public Output<String> saslJaasConfig() {
    return connectionString.applyValue(EventHubsAccess::saslJaasConfig);
  }

  /// The app settings the Kafka triggers consume with, see [KafkaTrigger], which are secret
  public Output<Map<String, String>> triggerEnvironment() {
    return Output.tuple(bootstrapServers, connectionString).applyValue(t -> Map.of(
        KafkaTrigger.BROKERS_SETTING, t.t1,
        KafkaTrigger.CONNECTION_STRING_SETTING, t.t2
    ));
  }

  /// What [DeploymentDiagram] draws of it
  Output<DiagramModel.EventHubsAccess> diagram() {
    return diagram;
  }

  static String resourceGroup(String namespaceId) {
    return parse(namespaceId).group(1);
  }

  static String namespaceName(String namespaceId) {
    return parse(namespaceId).group(2);
  }

  static String bootstrapServers(String namespaceName) {
    return namespaceName + ".servicebus.windows.net:9093";
  }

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
