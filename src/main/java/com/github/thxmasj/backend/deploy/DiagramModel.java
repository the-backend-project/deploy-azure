package com.github.thxmasj.backend.deploy;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/// What the components create, as [DeploymentDiagram] draws it: each component gives a node of its own, with the names
/// of its resources and the resource ids it is given, which tie the nodes together.
final class DiagramModel {

  /// Whether the program runs to draw the diagram, under the mocks of [DeploymentDiagram], which needs neither Docker
  /// nor Azure: a [FunctionsApp] then neither inspects nor exports its image, nor looks up the public IP address of the
  /// deploying machine, and a [SqlDatabase] doesn't ask the Azure CLI who its administrator is.
  static volatile boolean drawing;

  private DiagramModel() {}

  /// A [FunctionsApp]
  ///
  /// @param name the name of the application
  /// @param image the image the deployment package is built from, as given to the application
  /// @param group the name of its resource group, which also holds its Key Vault
  /// @param hostName the host name of its function app
  /// @param environment its environment variables but the secret ones, which may hold the URLs of other applications
  /// @param databaseId the resource id of its database, if it has one
  record App(
      String name,
      String image,
      String group,
      String hostName,
      Map<String, String> environment,
      Optional<String> databaseId
  ) {}

  /// A [SqlDatabase]
  record Database(String name, String group, String server, String database, String databaseId) {}

  /// A [ContainerRegistry]
  record Registry(String name, String group, String registry) {}

  /// An [EventHubs] namespace
  record EventHubs(String name, String group, String namespace, List<String> eventHubs, String namespaceId) {}

  /// An [EventHubsAccess], whose name is that of the application it is for
  record EventHubsAccess(String name, String namespaceId) {}

}
