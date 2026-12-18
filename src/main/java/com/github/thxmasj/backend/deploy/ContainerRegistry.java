package com.github.thxmasj.backend.deploy;

import com.pulumi.azurenative.containerregistry.Registry;
import com.pulumi.azurenative.containerregistry.RegistryArgs;
import com.pulumi.azurenative.containerregistry.enums.SkuName;
import com.pulumi.azurenative.containerregistry.inputs.SkuArgs;
import com.pulumi.azurenative.resources.ResourceGroup;
import com.pulumi.azurenative.resources.ResourceGroupArgs;
import com.pulumi.core.Output;
import com.pulumi.resources.ComponentResource;
import com.pulumi.resources.ComponentResourceOptions;
import com.pulumi.resources.CustomResourceOptions;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/// A container registry of the Basic tier, which the deployment pushes the images of one or more applications with a
/// database to, deployed as a [FunctionsApp] each, for Azure Container Instances to run their migrate admin processes
/// from, see [FunctionsAppArgs.Database]. Each application's images are in a repository named after it. It is in a
/// resource group of its own, so that the applications may be deployed and destroyed independently of it.
public final class ContainerRegistry extends ComponentResource {

  private static final Pattern REGISTRY_ID = Pattern.compile(
      "/subscriptions/[^/]+/resourceGroups/([^/]+)/providers/Microsoft\\.ContainerRegistry/registries/([^/]+)",
      Pattern.CASE_INSENSITIVE);

  private final Output<String> registryId;
  private final Output<DiagramModel.Registry> diagram;

  /// @param name the name the resources are named after: lower case letters, digits and hyphens, starting with a
  ///     letter, at most 40
  public ContainerRegistry(String name, ComponentResourceOptions options) {
    super("tits:azure:ContainerRegistry", name, options);
    if (!name.matches("[a-z][a-z0-9-]{0,39}"))
      throw new IllegalArgumentException("Name must be lower case letters, digits and hyphens, but is " + name);

    var child = CustomResourceOptions.builder().parent(this).build();
    var group = new ResourceGroup(name, ResourceGroupArgs.Empty, child);
    // The name of a registry is at most 50 letters and digits, including the 8 random characters Pulumi adds, and
    // globally unique, as it is the first label of the host name
    var registry = new Registry(name.replace("-", ""), RegistryArgs.builder()
        .resourceGroupName(group.name())
        .sku(SkuArgs.builder().name(SkuName.Basic).build())
        .adminUserEnabled(false)
        .build(), child);

    this.registryId = registry.id();
    this.diagram = Output.tuple(group.name(), registry.name()).applyValue(t ->
        new DiagramModel.Registry(name, t.t1, t.t2));
    registerOutputs(Map.of("registryId", registryId));
  }

  /// The resource id of the registry, which [FunctionsAppArgs.Database] takes, also in a stack of its own
  public Output<String> registryId() {
    return registryId;
  }

  /// What [DeploymentDiagram] draws of it
  Output<DiagramModel.Registry> diagram() {
    return diagram;
  }

  static String resourceGroup(String registryId) {
    return parse(registryId).group(1);
  }

  static String registryName(String registryId) {
    return parse(registryId).group(2);
  }

  private static Matcher parse(String registryId) {
    Matcher matcher = REGISTRY_ID.matcher(registryId);
    if (!matcher.matches())
      throw new IllegalArgumentException("Not the resource id of a container registry: " + registryId);
    return matcher;
  }

}
