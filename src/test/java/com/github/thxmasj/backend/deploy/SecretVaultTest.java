package com.github.thxmasj.backend.deploy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.pulumi.core.Output;
import com.pulumi.resources.ComponentResource;
import com.pulumi.resources.ComponentResourceOptions;
import com.pulumi.test.Mocks;
import com.pulumi.test.PulumiTest;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;
import org.assertj.core.api.InstanceOfAssertFactories;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;

public class SecretVaultTest {

  private static final String VAULT = "azure-native:keyvault:Vault";
  private static final String SECRET = "azure-native:keyvault:Secret";
  private static final String ROLE_ASSIGNMENT = "azure-native:authorization:RoleAssignment";

  // The resources registered, with their inputs
  private final List<Mocks.ResourceArgs> registered = new CopyOnWriteArrayList<>();
  // The app settings of the secrets
  private final AtomicReference<Map<String, String>> settings = new AtomicReference<>();

  @AfterAll
  static void cleanup() {
    PulumiTest.cleanup();
  }

  @Test
  void theVaultAuthorizesWithRbac() {
    create(Map.of("SIGNING_KEYS", "keys"));

    assertThat(registered).filteredOn(r -> r.type.equals(VAULT)).singleElement().satisfies(vault -> {
      assertThat(vault.name).isEqualTo("shopapi");
      assertThat(vault.inputs).containsEntry("resourceGroupName", "shop-api");
      assertThat(vault.inputs.get("properties")).asInstanceOf(InstanceOfAssertFactories.MAP)
          .containsEntry("tenantId", "tenant")
          .containsEntry("enableRbacAuthorization", true)
          .containsEntry("softDeleteRetentionInDays", 7.0)
          .doesNotContainKey("enablePurgeProtection");
    });
  }

  @Test
  void theIdentityMayReadTheSecrets() {
    create(Map.of("SIGNING_KEYS", "keys"));

    assertThat(registered).filteredOn(r -> r.type.equals(ROLE_ASSIGNMENT)).singleElement().satisfies(access ->
        assertThat(access.inputs)
            .containsEntry("scope", "shopapi-id")
            .containsEntry("principalId", "principal")
            .containsEntry("roleDefinitionId", "/subscriptions/subscription/providers/Microsoft.Authorization/"
                + "roleDefinitions/" + SecretVault.KEY_VAULT_SECRETS_USER));
  }

  @Test
  void eachSecretIsKeptInTheVaultAndReferredTo() {
    Map<String, String> secrets = new LinkedHashMap<>();
    secrets.put("SIGNING_KEYS", "keys");
    secrets.put("KAFKA_SASL_JAAS_CONFIG", "config");
    create(secrets);

    assertThat(registered).filteredOn(r -> r.type.equals(SECRET))
        .extracting(r -> r.inputs.get("secretName"))
        .containsExactlyInAnyOrder("SIGNING-KEYS", "KAFKA-SASL-JAAS-CONFIG");
    assertThat(registered).filteredOn(r -> r.type.equals(SECRET)).allSatisfy(secret ->
        assertThat(secret.inputs).containsEntry("vaultName", "shopapi").containsEntry("resourceGroupName", "shop-api"));
    assertThat(settings.get()).containsExactlyInAnyOrderEntriesOf(Map.of(
        "SIGNING_KEYS", "@Microsoft.KeyVault(SecretUri=https://shopapi.vault.azure.net/secrets/SIGNING-KEYS/v1)",
        "KAFKA_SASL_JAAS_CONFIG",
        "@Microsoft.KeyVault(SecretUri=https://shopapi.vault.azure.net/secrets/KAFKA-SASL-JAAS-CONFIG/v1)"));
  }

  @Test
  void secretNamesHaveHyphensForUnderscores() {
    assertThat(SecretVault.secretName("UPSTREAM_CLIENT_SECRET")).isEqualTo("UPSTREAM-CLIENT-SECRET");
    assertThatThrownBy(() -> SecretVault.secretName("A.B")).hasMessageContaining("A.B");
  }

  @Test
  void variablesWithTheSameSecretNameAreRefused() {
    assertThatThrownBy(() -> create(Map.of("A_B", "1", "A-B", "2")))
        .hasStackTraceContaining("have the same name in Key Vault, A-B");
  }

  /// Creates the vault of an application named shop-api, with mocks giving each resource its name as its name and
  /// `-id` added as its id, and each secret a URI of version v1
  private void create(Map<String, String> secrets) {
    Mocks mocks = new Mocks() {
      @Override
      public CompletableFuture<ResourceResult> newResourceAsync(ResourceArgs args) {
        registered.add(args);
        var outputs = new HashMap<>(args.inputs);
        outputs.putIfAbsent("name", args.name);
        if (args.type.equals(SECRET)) {
          String uri = "https://" + args.inputs.get("vaultName") + ".vault.azure.net/secrets/"
              + args.inputs.get("secretName");
          outputs.put("properties", Map.of("secretUri", uri, "secretUriWithVersion", uri + "/v1"));
        }
        return CompletableFuture.completedFuture(ResourceResult.of(Optional.of(args.name + "-id"), outputs));
      }

      @Override
      public CompletableFuture<Map<String, Object>> callAsync(CallArgs args) {
        return CompletableFuture.completedFuture(Map.of(
            "tenantId", "tenant", "subscriptionId", "subscription", "objectId", "object", "clientId", "client"));
      }
    };
    PulumiTest.withMocks(mocks)
        .runTest(_ -> {
          var parent = new ComponentResource("test:index:App", "shop-api", ComponentResourceOptions.Empty);
          var vault = new SecretVault("shop-api", Output.of("shop-api"), null, Output.of("principal"),
              Output.ofSecret(secrets), parent);
          vault.references().applyValue(s -> {
            settings.set(s);
            return s;
          });
        })
        .throwOnError();
  }

}
