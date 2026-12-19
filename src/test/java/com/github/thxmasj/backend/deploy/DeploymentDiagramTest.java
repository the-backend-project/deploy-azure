package com.github.thxmasj.backend.deploy;

import static com.github.thxmasj.backend.deploy.FunctionsAppArgs.Database.database;
import static com.github.thxmasj.backend.deploy.FunctionsAppArgs.Environment.environment;
import static com.github.thxmasj.backend.deploy.FunctionsAppArgs.functionsAppArgs;
import static com.github.thxmasj.backend.deploy.SqlDatabaseArgs.sqlDatabaseArgs;
import static org.assertj.core.api.Assertions.assertThat;

import com.pulumi.Context;
import com.pulumi.core.Output;
import com.pulumi.resources.ComponentResourceOptions;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

public class DeploymentDiagramTest {

  private static final String OTHER_DATABASE =
      "/subscriptions/0000/resourceGroups/shared-db1234/providers/Microsoft.Sql/servers/shared-dbabcd/databases/shared";

  /// Two applications with a database, of which one knows the other's URL and produces to Event Hubs, and one
  /// without, all images which Docker has never seen
  private static void program(Context ctx) {
    var db = new SqlDatabase("shop-db", sqlDatabaseArgs().build(), ComponentResourceOptions.Empty);
    var events = new EventHubs("shop-events", List.of("orders", "payments"), 1, ComponentResourceOptions.Empty);
    var access = new EventHubsAccess("shop-api", events.namespaceId(), ComponentResourceOptions.Empty);
    var idpName = new FunctionsAppName("identity-provider", ComponentResourceOptions.Empty);
    new FunctionsApp(idpName, functionsAppArgs("ghcr.io/the-backend-project/identity-provider@sha256:0123")
        .database(database("identity_provider", "IdentityProvider", db.databaseId()))
        .environment(environment().urlVariables(List.of("ISSUER")))
        .build(), ComponentResourceOptions.Empty);
    new FunctionsApp("shop-api", functionsAppArgs("ghcr.io/example/shop-api:1.0")
        .database(database("shop", "Shop", db.databaseId()).deployerIp("192.0.2.1"))
        .environment(environment()
            .outputs(Map.of("TOKEN_ISSUER", idpName.url().applyValue(u -> u + "/"),
                "KAFKA_BOOTSTRAP_SERVERS", access.bootstrapServers()))
            .secrets(access.saslJaasConfig().applyValue(c -> Map.of("KAFKA_SASL_JAAS_CONFIG", c))))
        .build(), ComponentResourceOptions.Empty);
    new FunctionsApp("reports", functionsAppArgs("reports")
        .database(database("reports", "Reports", Output.of(OTHER_DATABASE)))
        .build(), ComponentResourceOptions.Empty);
  }

  @Test
  void theResourcesOfEachComponentAreInAResourceGroupOfTheirOwn() {
    String plantUml = DeploymentDiagram.of(DeploymentDiagramTest::program)
        .configuration("shop", "dev", Map.of())
        .plantUml();

    assertThat(plantUml)
        .contains("""
              rectangle "resource group" <<group>> as identity_provider_group {
                node "<img:azure/Function-Apps.svg{scale=2}>\\n**identity-provider**\\n----\\n<<artifact>> identity-provider" <<function app>> as identity_provider
                node "<img:azure/Key-Vaults.svg{scale=1.5}>\\nKey Vault" <<Key Vault>> as identity_provider_vault
                node "<img:azure/Function-Apps.svg{scale=2}>\\n**identity-provider-migrate**\\n----\\n<<artifact>> identity-provider migrate" <<function app>> as identity_provider_migrate
              }
            """)
        .contains("<<artifact>> shop-api\" <<function app>> as shop_api\n")
        .doesNotContain("registry")
        .contains("""
                node "<img:azure/Event-Hubs.svg{scale=2}>\\n**shop-events**" <<Event Hubs namespace>> as shop_events {
                  queue "orders" <<event hub>> as shop_events_hub1
                  queue "payments" <<event hub>> as shop_events_hub2
                }
            """)
        .contains("""
              rectangle "resource group" <<group>> as shop_db_group {
                node "<img:azure/SQL-Server.svg{scale=2}>\\n**shop-db**" <<SQL server>> as shop_db {
                  database "<img:azure/SQL-Database.svg{scale=2}>\\n**shop-db**" <<database>> as shop_db_database
                }
              }
            """);
  }

  @Test
  void thePathsAreThoseOfTheEnvironmentTheDatabasesAndEventHubs() {
    String plantUml = DeploymentDiagram.of(DeploymentDiagramTest::program)
        .configuration("shop", "dev", Map.of())
        .plantUml();

    assertThat(plantUml.lines().filter(l -> l.contains("->")).toList()).containsExactly(
        "identity_provider -right-> identity_provider_vault",
        "shop_api -right-> shop_api_vault",
        "reports -right-> reports_vault",
        "shop_api --> identity_provider : HTTPS",
        "identity_provider --> shop_db : TDS",
        "identity_provider_migrate --> shop_db : TDS",
        "shop_api --> shop_db : TDS",
        "shop_api_migrate --> shop_db : TDS",
        "reports --> shared_dbabcd : TDS",
        "reports_migrate --> shared_dbabcd : TDS",
        "shop_api --> shop_events : Kafka"
    );
  }

  @Test
  void aDatabaseOfAnotherStackIsDrawnFromItsResourceId() {
    String plantUml = DeploymentDiagram.of(DeploymentDiagramTest::program)
        .configuration("shop", "dev", Map.of())
        .plantUml();

    assertThat(plantUml)
        .contains("""
              rectangle "resource group of another stack" <<group>> as shared_dbabcd_group {
                node "<img:azure/SQL-Server.svg{scale=2}>\\n**shared-dbabcd**" <<SQL server>> as shared_dbabcd {
                  database "<img:azure/SQL-Database.svg{scale=2}>\\n**shared**" <<database>> as shared_dbabcd_database
            """)
        .contains("""
            note bottom of shop_db
              Firewall: Azure services,
              and the deploying machine
              Microsoft Entra authentication only
            end note
            """)
        .contains("""
            note bottom of shared_dbabcd
              Of another stack
              Firewall: the deploying machine
              Microsoft Entra authentication only
            end note
            """);
  }

  @Test
  void theNodesOutsideAzureAreTheApplications() {
    String plantUml = DeploymentDiagram.of(DeploymentDiagramTest::program)
        .configuration("shop", "dev", Map.of())
        .outside("""
            node "Browser" <<device>> as browser
            browser --> shop_api
            """)
        .plantUml();

    assertThat(plantUml).contains("}\n\nnode \"Browser\" <<device>> as browser\nbrowser --> shop_api\n\nidentity_provider -right->");
  }

  @Test
  void theDiagramIsDrawnWithTheIcons(@TempDir Path directory) throws Exception {
    Path svg = directory.resolve("images/deployment.svg");

    DeploymentDiagram.of(DeploymentDiagramTest::program)
        .configuration("shop", "dev", Map.of())
        .outside("""
            node "Browser" <<device>> as browser
            browser --> shop_api
            """)
        .draw(svg);

    String drawn = Files.readString(svg);
    assertThat(drawn)
        .startsWith("<svg")
        .contains("prefers-color-scheme:dark")
        .contains("shop-events", "identity-provider", "Browser")
        .doesNotContain("Cannot");
  }

  @Test
  void mainDrawsTheApplicationOfTheStack() {
    String plantUml = DeploymentDiagram.of(Main::stack)
        .configuration("tits-azure-functions", "hello-world", Map.of(
            "tits-azure-functions:image", "hello-world-api",
            "tits-azure-functions:database", "true",
            "tits-azure-functions:databaseSchema", "hello_world",
            "tits-azure-functions:databaseRole", "HelloWorld",
            "tits-azure-functions:deployerIp", "192.0.2.1",
            "tits-azure-functions:eventHubs", "[\"greetings\"]"))
        .plantUml();

    assertThat(plantUml.lines().filter(l -> l.contains("->")).toList()).containsExactly(
        "hello_world -right-> hello_world_vault",
        "hello_world --> hello_world_db : TDS",
        "hello_world_migrate --> hello_world_db : TDS",
        "hello_world --> hello_world_events : Kafka"
    );
  }

  /// Two applications in a virtual network, whose database has a private endpoint in it, and one outside it, sharing
  /// the database
  private static void networkProgram(Context ctx) {
    var network = new VirtualNetwork("shop-network", ComponentResourceOptions.Empty);
    var db = new SqlDatabase("shop-db", sqlDatabaseArgs().virtualNetworkId(network.virtualNetworkId()).build(),
        ComponentResourceOptions.Empty);
    new FunctionsApp("shop-api", functionsAppArgs("shop-api")
        .database(database("shop", "Shop", db.databaseId()).deployerIp("192.0.2.1"))
        .virtualNetworkId(network.virtualNetworkId())
        .build(), ComponentResourceOptions.Empty);
    new FunctionsApp("stub", functionsAppArgs("stub")
        .virtualNetworkId(network.virtualNetworkId())
        .build(), ComponentResourceOptions.Empty);
    new FunctionsApp("reports", functionsAppArgs("reports")
        .database(database("reports", "Reports", db.databaseId()).deployerIp("192.0.2.1"))
        .build(), ComponentResourceOptions.Empty);
  }

  @Test
  void theVirtualNetworkHasItsSubnetsAndThePrivateEndpointOfTheServer() {
    String plantUml = DeploymentDiagram.of(DeploymentDiagramTest::networkProgram)
        .configuration("shop", "dev", Map.of())
        .plantUml();

    assertThat(plantUml)
        .contains("""
              rectangle "resource group" <<group>> as shop_network_group {
                node "<img:azure/Virtual-Networks.svg{scale=2}>\\n**shop-network**\\n10.0.0.0/16" <<virtual network>> as shop_network {
                  rectangle "<img:azure/Subnet.svg{scale=1.5}>\\nfunctions\\n10.0.0.0/22" <<subnet>> as shop_network_functions
                  rectangle "<img:azure/Subnet.svg{scale=1.5}>\\nprivate-endpoints\\n10.0.4.0/24" <<subnet>> as shop_network_private_endpoints {
                    node "<img:azure/Private-Endpoints.svg{scale=1.5}>\\nshop-db" <<private endpoint>> as shop_db_endpoint
                  }
                }
              }
            """)
        .contains("""
            note bottom of shop_db
              Firewall: the deploying machine
              Private endpoint in shop-network
              Microsoft Entra authentication only
            end note
            """)
        .contains("A function app integrated with a virtual network sends its outbound traffic");
    // The application outside the network reaches the server at its public endpoint, which lets it through only if it
    // is the deploying machine
    assertThat(plantUml.lines().filter(l -> l.contains("->") || l.contains("..>")).toList()).containsExactly(
        "shop_api -right-> shop_api_vault",
        "stub -right-> stub_vault",
        "reports -right-> reports_vault",
        "shop_api --> shop_db_endpoint : TDS",
        "shop_api_migrate --> shop_db_endpoint : TDS",
        "reports --> shop_db : TDS",
        "reports_migrate --> shop_db : TDS",
        "shop_db_endpoint --> shop_db : Private Link",
        "shop_api ..> shop_network_functions : outbound",
        "shop_api_migrate ..> shop_network_functions : outbound",
        "stub ..> shop_network_functions : outbound"
    );
  }

  @Test
  void theNetworkIsDrawnWithTheIcons(@TempDir Path directory) throws Exception {
    Path svg = directory.resolve("deployment.svg");

    DeploymentDiagram.of(DeploymentDiagramTest::networkProgram).configuration("shop", "dev", Map.of()).draw(svg);

    assertThat(Files.readString(svg)).contains("shop-network", "private-endpoints").doesNotContain("Cannot");
  }

  @Test
  void mainCreatesTheVirtualNetworkAndTheDatabaseInIt() {
    String plantUml = DeploymentDiagram.of(Main::stack)
        .configuration("tits-azure-functions", "hello-world", Map.of(
            "tits-azure-functions:image", "hello-world-api",
            "tits-azure-functions:database", "true",
            "tits-azure-functions:databaseSchema", "hello_world",
            "tits-azure-functions:databaseRole", "HelloWorld",
            "tits-azure-functions:deployerIp", "192.0.2.1",
            "tits-azure-functions:virtualNetwork", "true"))
        .plantUml();

    assertThat(plantUml.lines().filter(l -> l.contains("->") || l.contains("..>")).toList()).containsExactly(
        "hello_world -right-> hello_world_vault",
        "hello_world --> hello_world_db_endpoint : TDS",
        "hello_world_migrate --> hello_world_db_endpoint : TDS",
        "hello_world_db_endpoint --> hello_world_db : Private Link",
        "hello_world ..> hello_world_network_functions : outbound",
        "hello_world_migrate ..> hello_world_network_functions : outbound"
    );
  }

  @Test
  void mainTakesTheVirtualNetworkOfAnotherStack() {
    String network = "/subscriptions/0000/resourceGroups/shared-network1234/providers/Microsoft.Network/virtualNetworks/shared-networkabcd";
    String plantUml = DeploymentDiagram.of(Main::stack)
        .configuration("tits-azure-functions", "stub", Map.of(
            "tits-azure-functions:image", "stub",
            "tits-azure-functions:virtualNetworkId", network))
        .plantUml();

    assertThat(plantUml)
        .contains("rectangle \"resource group of another stack\" <<group>> as shared_networkabcd_group {")
        .contains("stub ..> shared_networkabcd_functions : outbound");
  }

  @Test
  void theArtifactIsNamedAfterTheRepositoryOfTheImage() {
    assertThat(DeploymentDiagram.artifact("hello-world-api")).isEqualTo("hello-world-api");
    assertThat(DeploymentDiagram.artifact("hello-world-api:1.0")).isEqualTo("hello-world-api");
    assertThat(DeploymentDiagram.artifact("localhost:5000/shop/api:1.0")).isEqualTo("api");
    assertThat(DeploymentDiagram.artifact("ghcr.io/the-backend-project/idp@sha256:0123")).isEqualTo("idp");
  }

}
