package com.github.thxmasj.backend.deploy;

import static com.github.thxmasj.backend.deploy.ContainerAppArgs.containerAppArgs;
import static com.github.thxmasj.backend.deploy.FunctionsAppArgs.Database.database;
import static com.github.thxmasj.backend.deploy.FunctionsAppArgs.Environment.environment;
import static com.github.thxmasj.backend.deploy.FunctionsAppArgs.functionsAppArgs;
import static com.github.thxmasj.backend.deploy.SqlDatabaseArgs.sqlDatabaseArgs;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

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
  void eachComponentGivesItsNodes() {
    String plantUml = DeploymentDiagram.of(DeploymentDiagramTest::program)
        .configuration("shop", "dev", Map.of())
        .plantUml();

    assertThat(plantUml)
        .contains("""
            node "Azure" <<cloud>> as azure {
              together {
                node "<img:azure/Function-Apps.svg{scale=2}>\\n**identity-provider**\\n----\\n<<artifact>> identity-provider" <<function app>> as identity_provider
                node "<img:azure/Function-Apps.svg{scale=2}>\\n**identity-provider-provision**\\n----\\n<<artifact>> deploy-azure-provision" <<function app>> as identity_provider_provision
                node "<img:azure/Function-Apps.svg{scale=2}>\\n**identity-provider-migrate**\\n----\\n<<artifact>> identity-provider migrate" <<function app>> as identity_provider_migrate
                node "<img:azure/Key-Vaults.svg{scale=1.5}>\\n**identityprovider**" <<Key Vault>> as identity_provider_vault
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
              node "<img:azure/SQL-Server.svg{scale=2}>\\n**shop-db**" <<SQL server>> as shop_db {
                database "<img:azure/SQL-Database.svg{scale=2}>\\n**shop-db**" <<database>> as shop_db_database
              }
            """)
        .doesNotContain("<<group>>", "\" <<virtual network>>");
    assertThat(legend(plantUml)).contains("The function apps of an application and its Key Vault are in a resource "
        + "group of their own, and so is each SQL server and Event Hubs namespace.");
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
        "identity_provider_provision --> shop_db : TDS",
        "identity_provider_migrate --> shop_db : TDS",
        "shop_api --> shop_db : TDS",
        "shop_api_provision --> shop_db : TDS",
        "shop_api_migrate --> shop_db : TDS",
        "reports --> shared_dbabcd : TDS",
        "reports_provision --> shared_dbabcd : TDS",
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
              node "<img:azure/SQL-Server.svg{scale=2}>\\n**shared-dbabcd**\\n//of another stack//" <<SQL server>> as shared_dbabcd {
                database "<img:azure/SQL-Database.svg{scale=2}>\\n**shared**" <<database>> as shared_dbabcd_database
            """)
        .contains("""
            note bottom of shop_db
              Firewall: Azure services
              Microsoft Entra authentication only
            end note
            """)
        .contains("""
            note bottom of shared_dbabcd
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
        "hello_world_provision --> hello_world_db : TDS",
        "hello_world_migrate --> hello_world_db : TDS",
        "hello_world --> hello_world_events : Kafka"
    );
  }

  /// Two applications in a virtual network, whose database has a private endpoint in it, and one outside it, with a
  /// database of another stack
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
        .database(database("reports", "Reports", Output.of(OTHER_DATABASE)).deployerIp("192.0.2.1"))
        .build(), ComponentResourceOptions.Empty);
  }

  @Test
  void theFunctionAppsAndThePrivateEndpointAreInTheSubnetsOfTheVirtualNetwork() {
    String plantUml = DeploymentDiagram.of(DeploymentDiagramTest::networkProgram)
        .configuration("shop", "dev", Map.of())
        .plantUml();

    assertThat(plantUml)
        .contains("""
            node "Azure" <<cloud>> as azure {
              node "<img:azure/Key-Vaults.svg{scale=1.5}>\\n**shopapi**" <<Key Vault>> as shop_api_vault
              node "<img:azure/Key-Vaults.svg{scale=1.5}>\\n**stub**" <<Key Vault>> as stub_vault
              together {
                node "<img:azure/Function-Apps.svg{scale=2}>\\n**reports**\\n----\\n<<artifact>> reports" <<function app>> as reports
                node "<img:azure/Function-Apps.svg{scale=2}>\\n**reports-provision**\\n----\\n<<artifact>> deploy-azure-provision" <<function app>> as reports_provision
                node "<img:azure/Function-Apps.svg{scale=2}>\\n**reports-migrate**\\n----\\n<<artifact>> reports migrate" <<function app>> as reports_migrate
                node "<img:azure/Key-Vaults.svg{scale=1.5}>\\n**reports**" <<Key Vault>> as reports_vault
              }
              rectangle "<img:azure/Virtual-Networks.svg{scale=2}>\\n**shop-network**\\n10.0.0.0/16" <<virtual network>> as shop_network {
                rectangle "<img:azure/Subnet.svg{scale=1.5}>\\nfunctions\\n10.0.0.0/22" <<subnet>> as shop_network_functions {
                  node "<img:azure/Function-Apps.svg{scale=2}>\\n**shop-api**\\n----\\n<<artifact>> shop-api" <<function app>> as shop_api
                  node "<img:azure/Function-Apps.svg{scale=2}>\\n**shop-api-provision**\\n----\\n<<artifact>> deploy-azure-provision" <<function app>> as shop_api_provision
                  node "<img:azure/Function-Apps.svg{scale=2}>\\n**shop-api-migrate**\\n----\\n<<artifact>> shop-api migrate" <<function app>> as shop_api_migrate
                  node "<img:azure/Function-Apps.svg{scale=2}>\\n**stub**\\n----\\n<<artifact>> stub" <<function app>> as stub
                }
                rectangle "<img:azure/Subnet.svg{scale=1.5}>\\nprivate-endpoints\\n10.0.4.0/24" <<subnet>> as shop_network_private_endpoints {
                  node "<img:azure/Private-Endpoints.svg{scale=1.5}>\\nshop-db" <<private endpoint>> as shop_db_endpoint
                }
              }
              node "<img:azure/SQL-Server.svg{scale=2}>\\n**shop-db**" <<SQL server>> as shop_db {
            """)
        .contains("""
            note bottom of shop_db
              Public endpoint disabled
              Private endpoint in shop-network
              Microsoft Entra authentication only
            end note
            """);
    assertThat(legend(plantUml))
        .contains("A function app in a subnet of a virtual network sends its outbound traffic through the subnet")
        .contains("and so is each SQL server and virtual network.");
    // The application outside the network reaches the server of another stack at its public endpoint. Being in the
    // subnet of function apps says that a function app's outbound traffic goes through it, without a path to it.
    assertThat(plantUml.lines().filter(l -> l.contains("->") || l.contains("..>")).toList()).containsExactly(
        "shop_api -down-> shop_api_vault",
        "stub -down-> stub_vault",
        "reports -right-> reports_vault",
        "shop_api --> shop_db_endpoint : TDS",
        "shop_api_provision --> shop_db_endpoint : TDS",
        "shop_api_migrate --> shop_db_endpoint : TDS",
        "reports --> shared_dbabcd : TDS",
        "reports_provision --> shared_dbabcd : TDS",
        "reports_migrate --> shared_dbabcd : TDS",
        "shop_db_endpoint --> shop_db : Private Link"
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
        "hello_world -down-> hello_world_vault",
        "hello_world --> hello_world_db_endpoint : TDS",
        "hello_world_provision --> hello_world_db_endpoint : TDS",
        "hello_world_migrate --> hello_world_db_endpoint : TDS",
        "hello_world_db_endpoint --> hello_world_db : Private Link"
    );
    assertThat(plantUml).contains("""
            rectangle "<img:azure/Subnet.svg{scale=1.5}>\\nfunctions\\n10.0.0.0/22" <<subnet>> as hello_world_network_functions {
              node "<img:azure/Function-Apps.svg{scale=2}>\\n**hello-world**\\n----\\n<<artifact>> hello-world-api" <<function app>> as hello_world
              node "<img:azure/Function-Apps.svg{scale=2}>\\n**hello-world-provision**\\n----\\n<<artifact>> deploy-azure-provision" <<function app>> as hello_world_provision
              node "<img:azure/Function-Apps.svg{scale=2}>\\n**hello-world-migrate**\\n----\\n<<artifact>> hello-world-api migrate" <<function app>> as hello_world_migrate
            }
        """);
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
        .contains("""
              rectangle "<img:azure/Virtual-Networks.svg{scale=2}>\\n**shared-networkabcd**\\n10.0.0.0/16\\n//of another stack//" <<virtual network>> as shared_networkabcd {
                rectangle "<img:azure/Subnet.svg{scale=1.5}>\\nfunctions\\n10.0.0.0/22" <<subnet>> as shared_networkabcd_functions {
                  node "<img:azure/Function-Apps.svg{scale=2}>\\n**stub**\\n----\\n<<artifact>> stub" <<function app>> as stub
                }
            """)
        .doesNotContain("..>");
  }

  /// An application on Functions which calls one on Container Apps
  private static void containerProgram(Context ctx) {
    var engine = new ContainerApp("engine", containerAppArgs("ghcr.io/example/engine@sha256:0123").build(),
        ComponentResourceOptions.Empty);
    new FunctionsApp("api", functionsAppArgs("api")
        .environment(environment().outputs(Map.of("ENGINE_URL", engine.url())))
        .build(), ComponentResourceOptions.Empty);
  }

  @Test
  void aContainerAppIsDrawnWithTheImageItRuns() {
    String plantUml = DeploymentDiagram.of(DeploymentDiagramTest::containerProgram)
        .configuration("shop", "dev", Map.of())
        .plantUml();

    assertThat(plantUml).contains("""
          together {
            node "<img:azure/Container-Apps-Environments.svg{scale=2}>\\n**engine**\\n----\\n<<artifact>> engine" <<container app>> as engine
            node "<img:azure/Key-Vaults.svg{scale=1.5}>\\n**engine**" <<Key Vault>> as engine_vault
          }
        """);
    assertThat(plantUml.lines().filter(l -> l.contains("->")).toList()).containsExactly(
        "engine -right-> engine_vault",
        "api -right-> api_vault",
        "api --> engine : HTTPS"
    );
    assertThat(legend(plantUml))
        .contains("HTTPS paths reach the URL of a function app or container app.")
        .contains("The function apps or container app of an application and its Key Vault are in a resource group")
        .contains("The artifact of a container app is the image of its name, which it runs as it is");
  }

  @Test
  void theContainerAppIsDrawnWithTheIcons(@TempDir Path directory) throws Exception {
    Path svg = directory.resolve("deployment.svg");

    DeploymentDiagram.of(DeploymentDiagramTest::containerProgram).configuration("shop", "dev", Map.of()).draw(svg);

    assertThat(Files.readString(svg)).contains("engine", "container app").doesNotContain("Cannot");
  }

  @Test
  void mainDeploysToContainerApps() {
    String plantUml = DeploymentDiagram.of(Main::stack)
        .configuration("tits-azure-functions", "engine", Map.of(
            "tits-azure-functions:image", "ghcr.io/example/engine@sha256:0123",
            "tits-azure-functions:hosting", "containerApps",
            "tits-azure-functions:cpu", "2",
            "tits-azure-functions:eventHubs", "[\"analyses\"]"))
        .plantUml();

    assertThat(plantUml)
        .contains("<<artifact>> engine\" <<container app>> as engine\n")
        .doesNotContain("<<function app>>");
    assertThat(plantUml.lines().filter(l -> l.contains("->")).toList()).containsExactly(
        "engine -right-> engine_vault",
        "engine --> engine_events : Kafka"
    );
    assertThat(legend(plantUml)).contains("The container app of an application and its Key Vault")
        .doesNotContain("function app");
  }

  @Test
  void mainDeploysThePackageOfARelease() {
    String plantUml = DeploymentDiagram.of(Main::stack)
        .configuration("tits-azure-functions", "engine", Map.of(
            "tits-azure-functions:imagePackage", "kibitzer-engine",
            "tits-azure-functions:registry", "The-Backend-Project",
            "tits-azure-functions:hosting", "containerApps"))
        .plantUml();

    assertThat(plantUml).contains("<<artifact>> kibitzer-engine\" <<container app>> as engine\n");
  }

  @Test
  void mainNeedsAnImageOrAPackage() {
    assertThatThrownBy(() -> DeploymentDiagram.of(Main::stack)
        .configuration("tits-azure-functions", "engine", Map.of()).plantUml())
        .hasStackTraceContaining("Set image, the image of the application, or imagePackage");
  }

  @Test
  void mainDeploysNoDatabaseOrVirtualNetworkToContainerApps() {
    assertThatThrownBy(() -> DeploymentDiagram.of(Main::stack)
        .configuration("tits-azure-functions", "engine", Map.of(
            "tits-azure-functions:image", "engine",
            "tits-azure-functions:hosting", "containerApps",
            "tits-azure-functions:database", "true",
            "tits-azure-functions:virtualNetwork", "true"))
        .plantUml())
        .hasStackTraceContaining("leave out database, virtualNetwork, or set hosting to functions");
    assertThatThrownBy(() -> DeploymentDiagram.of(Main::stack)
        .configuration("tits-azure-functions", "engine", Map.of(
            "tits-azure-functions:image", "engine",
            "tits-azure-functions:hosting", "kubernetes"))
        .plantUml())
        .hasStackTraceContaining("hosting must be functions or containerApps, not kubernetes");
  }

  /// The legend of the diagram, in one line
  private static String legend(String plantUml) {
    return plantUml.substring(plantUml.indexOf("legend bottom\n"), plantUml.indexOf("endlegend"))
        .replace("\n  ", " ");
  }

  @Test
  void theArtifactIsNamedAfterTheRepositoryOfTheImage() {
    assertThat(DeploymentDiagram.artifact("hello-world-api")).isEqualTo("hello-world-api");
    assertThat(DeploymentDiagram.artifact("hello-world-api:1.0")).isEqualTo("hello-world-api");
    assertThat(DeploymentDiagram.artifact("localhost:5000/shop/api:1.0")).isEqualTo("api");
    assertThat(DeploymentDiagram.artifact("ghcr.io/the-backend-project/idp@sha256:0123")).isEqualTo("idp");
  }

}
