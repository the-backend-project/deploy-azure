package com.github.thxmasj.backend.deploy;

import com.pulumi.azurenative.authorization.AuthorizationFunctions;
import com.pulumi.azurenative.authorization.RoleAssignment;
import com.pulumi.azurenative.authorization.RoleAssignmentArgs;
import com.pulumi.azurenative.authorization.enums.PrincipalType;
import com.pulumi.azurenative.keyvault.Secret;
import com.pulumi.azurenative.keyvault.SecretArgs;
import com.pulumi.azurenative.keyvault.Vault;
import com.pulumi.azurenative.keyvault.VaultArgs;
import com.pulumi.azurenative.keyvault.enums.SkuFamily;
import com.pulumi.azurenative.keyvault.enums.SkuName;
import com.pulumi.azurenative.keyvault.inputs.SecretPropertiesArgs;
import com.pulumi.azurenative.keyvault.inputs.SkuArgs;
import com.pulumi.azurenative.keyvault.inputs.VaultPropertiesArgs;
import com.pulumi.core.Either;
import com.pulumi.core.Output;
import com.pulumi.resources.CustomResourceOptions;
import com.pulumi.resources.Resource;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/// A Key Vault holding the secret environment variables of an application, see
/// [FunctionsAppArgs.Environment#secrets()], which its function app reads as
/// [Key Vault references](https://learn.microsoft.com/azure/app-service/app-service-key-vault-references), and its
/// container app as [secrets](https://learn.microsoft.com/azure/container-apps/manage-secrets) in Key Vault, with a
/// user-assigned managed identity. The secrets are thus kept in the vault, and the app settings, or the secrets of the
/// container app, only point to them.
///
/// The vault authorizes with Azure RBAC: the identity may read the secrets, and the deploying principal writes them
/// through Azure Resource Manager, which its rights on the resource group allow. Deleted vaults and secrets are kept
/// for 7 days, the least Azure allows, and may be purged, as purge protection is off.
///
/// Each reference names a version of its secret, so that a new value changes the app setting, which restarts the app
/// with it, or the secret of the container app, which makes a new revision, rather than being picked up within a day.
final class SecretVault {

  /// Key Vault Secrets User, which may read the secrets
  static final String KEY_VAULT_SECRETS_USER = "4633458b-17de-408a-b874-0445c86b69e6";
  /// The names of the secrets of a vault
  private static final Pattern SECRET_NAME = Pattern.compile("[0-9A-Za-z-]{1,127}");

  private final Vault vault;
  private final RoleAssignment access;
  private final Output<Map<String, String>> secretUris;

  /// @param name          the name of the application, which the resources are named after
  /// @param resourceGroup the name of the resource group of the application
  /// @param location      the region of the vault, or `null` for the region of the provider, `azure-native:location`
  /// @param principalId   the principal id of the identity which reads the secrets
  /// @param secrets       the secret environment variables, by name
  /// @param parent        the parent of the resources
  SecretVault(String name, Output<String> resourceGroup, Output<String> location, Output<String> principalId,
      Output<Map<String, String>> secrets, Resource parent) {
    // Vault names are at most 24 letters, digits and hyphens, including the 8 random characters added
    String vaultName = name.replace("-", "");
    vaultName = vaultName.substring(0, Math.min(16, vaultName.length()));
    this.vault = new Vault(vaultName, VaultArgs.builder()
        .resourceGroupName(resourceGroup)
        .location(location)
        .properties(AuthorizationFunctions.getClientConfig().applyValue(c -> VaultPropertiesArgs.builder()
            .tenantId(c.tenantId())
            .sku(SkuArgs.builder().family(Either.ofRight(SkuFamily.A)).name(SkuName.Standard).build())
            .enableRbacAuthorization(true)
            .softDeleteRetentionInDays(7)
            .build()))
        .build(), CustomResourceOptions.builder().parent(parent).build());
    this.access = new RoleAssignment(name + "-secrets", RoleAssignmentArgs.builder()
        .scope(vault.id())
        .roleDefinitionId(AuthorizationFunctions.getClientConfig().applyValue(c ->
            "/subscriptions/" + c.subscriptionId() + "/providers/Microsoft.Authorization/roleDefinitions/"
                + KEY_VAULT_SECRETS_USER))
        .principalId(principalId)
        .principalType(PrincipalType.ServicePrincipal)
        .build(), CustomResourceOptions.builder().parent(parent).build());
    // The names of the secrets are only known once the map is, so the secrets are created when it is
    this.secretUris = secrets.apply(environment -> {
      Map<String, String> variables = new HashMap<>();
      List<Output<Map.Entry<String, String>>> references = environment.entrySet().stream().map(variable -> {
        String secretName = secretName(variable.getKey());
        String other = variables.put(secretName, variable.getKey());
        if (other != null)
          throw new IllegalArgumentException("The secret environment variables " + other + " and "
              + variable.getKey() + " have the same name in Key Vault, " + secretName);
        var secret = new Secret(name + "-" + secretName, SecretArgs.builder()
            .resourceGroupName(resourceGroup)
            .vaultName(vault.name())
            .secretName(secretName)
            .properties(SecretPropertiesArgs.builder().value(Output.ofSecret(variable.getValue())).build())
            .build(), CustomResourceOptions.builder().parent(parent).build());
        return secret.properties().applyValue(p -> Map.entry(variable.getKey(), p.secretUriWithVersion()));
      }).toList();
      return Output.all(references).applyValue(entries -> {
        Map<String, String> map = new LinkedHashMap<>();
        entries.forEach(e -> map.put(e.getKey(), e.getValue()));
        return map;
      });
    });
  }

  /// The values of the app settings of the secret environment variables, by name, each a reference to its secret
  Output<Map<String, String>> references() {
    return secretUris.applyValue(uris -> {
      Map<String, String> references = new LinkedHashMap<>();
      uris.forEach((variable, uri) -> references.put(variable, reference(uri)));
      return references;
    });
  }

  /// The URIs of the secrets of the secret environment variables, by name, each with the version of its secret
  Output<Map<String, String>> secretUris() {
    return secretUris;
  }

  /// The identity's access to the secrets, which the function app, or the container app, must have before it resolves
  /// them
  RoleAssignment access() {
    return access;
  }

  Output<String> name() {
    return vault.name();
  }

  /// The URI of the vault, e.g. `https://shop1a2b3c4d.vault.azure.net/`
  Output<String> uri() {
    return vault.properties().applyValue(p -> p.vaultUri());
  }

  /// The name of the secret of an environment variable, which may only have letters, digits and hyphens: its name with
  /// underscores replaced by hyphens
  static String secretName(String variable) {
    String secretName = variable.replace('_', '-');
    if (!SECRET_NAME.matcher(secretName).matches())
      throw new IllegalArgumentException("The secret environment variable " + variable
          + " can't be kept in Key Vault, whose secrets are named with letters, digits and hyphens, at most 127");
    return secretName;
  }

  /// The value of an app setting which the function app resolves to the secret
  static String reference(String secretUri) {
    return "@Microsoft.KeyVault(SecretUri=" + secretUri + ")";
  }
}
