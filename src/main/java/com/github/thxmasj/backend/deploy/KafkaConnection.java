package com.github.thxmasj.backend.deploy;

import com.pulumi.core.Output;
import java.util.List;

/// How a [FunctionsApp] connects to an Event Hubs namespace with the Kafka protocol: the application's Kafka clients,
/// such as the producer of the Kafka outbox, and the Kafka triggers of the Functions host, which deliver records to
/// the Kafka inbox.
///
/// The application authenticates with the connection string of an authorization rule of its own on the namespace,
/// which may send and listen, with SASL `PLAIN`. Which environment variables the application reads its Kafka settings
/// from is the application's own, so they are named here. Those with constant values, such as `security.protocol`
/// `SASL_SSL` and `sasl.mechanism` `PLAIN`, are set with [FunctionsAppArgs#environment()].
///
/// @param namespaceId the resource id of the namespace, see [EventHubs#namespaceId()]
/// @param bootstrapServersEnvironment name of the environment variable set to the Kafka endpoint of the namespace, the
///     `bootstrap.servers` of the clients, or `null` for none
/// @param saslJaasConfigEnvironment name of the environment variable set to the `sasl.jaas.config` of the clients,
///     which holds the connection string, or `null` for none. It is kept secret by Pulumi.
/// @param triggers the functions with a Kafka trigger
public record KafkaConnection(
    Output<String> namespaceId,
    String bootstrapServersEnvironment,
    String saslJaasConfigEnvironment,
    List<KafkaTrigger> triggers
) {

  public KafkaConnection {
    triggers = List.copyOf(triggers);
  }

}
