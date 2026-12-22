package com.github.thxmasj.backend.deploy;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/// What the components create, as [DeploymentDiagram] draws it: each component gives a node of its own, with the names
/// of its resources and the resource ids it is given, which tie the nodes together.
final class DiagramModel {

  /// Whether the program runs to draw the diagram, under the mocks of [DeploymentDiagram], which needs neither Docker
  /// nor Azure: a [FunctionsApp] then neither inspects nor exports its images, nor looks up the public IP address of
  /// the deploying machine, and a [ContainerApp] doesn't pin its image by its digest.
  static volatile boolean drawing;

  private DiagramModel() {}

  /// A [FunctionsApp] or a [ContainerApp]
  ///
  /// @param name the name of the application
  /// @param containerApp whether it is a [ContainerApp], which has no database and no virtual network
  /// @param image the image the deployment package is built from, or which the container app runs, as given to the
  ///     application
  /// @param group the name of its resource group, which also holds its Key Vault
  /// @param keyVault the name of its Key Vault
  /// @param hostName the host name of its function app or container app
  /// @param environment its environment variables but the secret ones, which may hold the URLs of other applications
  /// @param databaseId the resource id of its database, if it has one, which its provisioning and its migrate admin
  ///     process run against, each in a function app of its own
  /// @param provisionImage the image the package provisioning its database is built from, if it has a database
  /// @param virtualNetworkId the resource id of the virtual network its function apps are integrated with, if they are
  record App(
      String name,
      boolean containerApp,
      String image,
      String group,
      String keyVault,
      String hostName,
      Map<String, String> environment,
      Optional<String> databaseId,
      Optional<String> provisionImage,
      Optional<String> virtualNetworkId
  ) {}

  /// A [SqlDatabase]
  ///
  /// @param virtualNetworkId the resource id of the virtual network the server has a private endpoint in, if it has
  record Database(
      String name,
      String group,
      String server,
      String database,
      String databaseId,
      Optional<String> virtualNetworkId
  ) {}

  /// A [VirtualNetwork]
  record Network(String name, String group, String network, String virtualNetworkId) {}

  /// An [EventHubs] namespace
  record EventHubs(String name, String group, String namespace, List<String> eventHubs, String namespaceId) {}

  /// An [EventHubsAccess], whose name is that of the application it is for
  record EventHubsAccess(String name, String namespaceId) {}

}
