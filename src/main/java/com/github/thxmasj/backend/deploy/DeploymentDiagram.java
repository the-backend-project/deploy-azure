package com.github.thxmasj.backend.deploy;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.stream.Collectors.joining;

import com.pulumi.Context;
import com.pulumi.core.Output;
import com.pulumi.resources.Resource;
import com.pulumi.test.Mocks;
import com.pulumi.test.PulumiTest;
import com.pulumi.test.TestOptions;
import com.pulumi.test.TestResult;
import com.pulumi.test.internal.PulumiTestInternal;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import net.sourceforge.plantuml.FileFormat;
import net.sourceforge.plantuml.FileFormatOption;
import net.sourceforge.plantuml.GeneratedImage;
import net.sourceforge.plantuml.SourceFileReader;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/// A UML deployment diagram of what a Pulumi program's components create, drawn from the program rather than by hand,
/// so that it can't drift from what is deployed. The program is run with the configuration of a stack under Pulumi's
/// mocks, which create nothing and need neither Azure nor Docker: a [FunctionsApp] then neither inspects nor exports its
/// image, a [ContainerApp] doesn't pin its image, and a [Release] doesn't look up its images. The components, [FunctionsApp], [ContainerApp], [SqlDatabase],
/// [VirtualNetwork], [EventHubs] and [EventHubsAccess], each tell what they create, and the diagram shows:
///
/// - **Nodes**: the function app or container app of each application and its Key Vault, and, for an application with
///   a database, the function apps provisioning its database and running its migrate admin process, each SQL server
///   with its database, and each Event Hubs namespace with its event hubs. A database, network or namespace of another stack, which a program gives by its resource id, is
///   drawn too, and says so. Each is labelled with the name of its resource, as a Key Vault is with the one in the
///   stack output `keyVaultName`.
/// - **Virtual networks**, each a boundary holding a boundary for each of its subnets, with the function apps
///   integrated with the network in its subnet of function apps, and the private endpoints of SQL servers in its subnet
///   of private endpoints. What isn't in a network, such as a Key Vault, is drawn outside it. The legend, rather than a
///   box, says which resources share a resource group, as a function app in a network is in a resource group other
///   than that of its network.
/// - **Artifacts**: on each function app, its deployment package, named after the image it is built from, and on each
///   container app, the image it runs.
/// - **Communication paths**: HTTPS from an application to each other one whose URL it is given in its environment,
///   TDS from each application with a database, from its provisioning and from its migrate admin process, to the SQL
///   server, or to its private endpoint, which leads on to the server, and Kafka to the Event Hubs namespace from each application with
///   an [EventHubsAccess] of its name.
/// - **Network**: a note on each SQL server with its firewall rules or its disabled public endpoint, and its
///   authentication, and a legend saying which
///   paths go to public endpoints and which stay in a virtual network, and that a function app in a subnet sends its
///   outbound traffic through it.
///
/// The icons are Microsoft's [Azure architecture icons](https://learn.microsoft.com/azure/architecture/icons/), V25,
/// whose terms permit their use, unchanged, in architecture diagrams and documentation.
///
/// Nodes that aren't resources of the program, such as the callers from outside Azure and the deploying machine, are
/// the application's to add, with [#outside(String)]. Their paths reach the nodes of the diagram by their aliases: a
/// function app's or container app's is the name of its application, with `_` for `-`, as in `identity_provider`, its
/// Key Vault's that with `_vault` added, and the function apps provisioning its database and running its migrate admin
/// process's that with `_provision` and `_migrate` added. An SQL server's, a virtual network's or a namespace's is the
/// name of its component the same way, or, for one of another stack, its own name. A private endpoint's is that of its
/// server with `_endpoint` added, and a subnet's that of its network with `_functions` or `_private_endpoints` added.
///
/// A program draws its diagram in a mode of its own, beside the one Pulumi runs, as [Main] does:
///
/// ```java
/// public static void main(String[] args) {
///   if (args.length == 2 && args[0].equals("diagram"))
///     DeploymentDiagram.of(Main::stack).outside(CALLERS).draw(Path.of(args[1]));
///   else
///     Pulumi.run(Main::stack);
/// }
/// ```
public final class DeploymentDiagram {

  /// The icons, in the resources next to this class, by the names the PlantUML gives them in `azure/`
  private static final List<String> ICONS = List.of(
      "Function-Apps.svg", "Key-Vaults.svg", "SQL-Server.svg", "SQL-Database.svg", "Event-Hubs.svg",
      "Virtual-Networks.svg", "Subnet.svg", "Private-Endpoints.svg", "Container-Apps-Environments.svg");

  /// The colours of the diagram in a dark theme, as the diagrams of the backend project's `diagram` library have
  /// them. PlantUML gives the colours in `style` attributes, which only `!important` overrides.
  private static final String DARK = """
      svg{color-scheme:light dark}
      @media (prefers-color-scheme:dark){
      text{fill:#E6EDF3!important}
      path,polygon,line,rect,ellipse{stroke:#9198A1!important}
      polygon[fill="#666666"],polygon[fill="#666"]{fill:#9198A1!important}
      }
      """;

  /// The name of the project in `Pulumi.yaml`, a top-level key
  private static final Pattern PROJECT_NAME = Pattern.compile("^name:\\s*[\"']?([^\"'\\s#]+)", Pattern.MULTILINE);

  private final Consumer<Context> program;
  private String outside = "";
  private String stack;
  private Configuration configuration;

  private DeploymentDiagram(Consumer<Context> program) {
    this.program = Objects.requireNonNull(program, "program");
  }

  /// The diagram of what the program creates
  ///
  /// @param program the Pulumi program, as given to `Pulumi.run`
  public static DeploymentDiagram of(Consumer<Context> program) {
    return new DeploymentDiagram(program);
  }

  /// Adds PlantUML for the nodes outside Azure, and their paths, which reach the nodes of the diagram by their
  /// aliases, see [DeploymentDiagram]. It comes after the nodes of the diagram. The diagram is drawn from the top down,
  /// so that a node with a path to Azure comes above it, and `-[hidden]right-` paths between such nodes order them from
  /// left to right.
  ///
  /// @param plantUml declarations of nodes and paths, without `@startuml` and `@enduml`
  public DeploymentDiagram outside(String plantUml) {
    this.outside = Objects.requireNonNull(plantUml, "plantUml");
    return this;
  }

  /// Runs the program with the configuration of the stack, rather than of the stack selected. Either way, the
  /// configuration is read with `pulumi config` in the current directory, which must be that of the project.
  public DeploymentDiagram stack(String stack) {
    this.stack = Objects.requireNonNull(stack, "stack");
    return this;
  }

  /// Runs the program with the configuration given, rather than that of a stack, as in a test
  ///
  /// @param project the name of the project, which the keys of the configuration start with, as in `project:key`
  /// @param stack the name of the stack
  /// @param configuration the settings, by their keys, each with its value as `pulumi config --json` gives it, objects
  ///     as JSON
  public DeploymentDiagram configuration(String project, String stack, Map<String, String> configuration) {
    this.configuration = new Configuration(project, stack, Map.copyOf(configuration), Set.of());
    return this;
  }

  /// The diagram in PlantUML, which expects the icons in the directory `azure` next to it, by the names of Microsoft's
  /// icons without their numbers, such as `Function-Apps.svg`
  public String plantUml() {
    return plantUml(run());
  }

  /// Draws the diagram as SVG, which follows the colour scheme of the page, light or dark
  ///
  /// @param svg the file to write, whose directory is created if it doesn't exist
  public void draw(Path svg) {
    String plantUml = plantUml();
    try {
      Path directory = Files.createTempDirectory("deployment-diagram");
      try {
        Files.createDirectories(directory.resolve("azure"));
        for (String icon : ICONS)
          try (InputStream in = Objects.requireNonNull(DeploymentDiagram.class.getResourceAsStream("azure/" + icon),
              icon)) {
            Files.copy(in, directory.resolve("azure").resolve(icon));
          }
        Path source = directory.resolve("deployment.puml");
        Files.writeString(source, plantUml);
        List<GeneratedImage> images = new SourceFileReader(false, source.toFile(), directory.toFile(),
            new FileFormatOption(FileFormat.SVG)).getGeneratedImages();
        if (images.size() != 1)
          throw new IllegalStateException("PlantUML drew " + images.size() + " diagrams, not one");
        GeneratedImage image = images.getFirst();
        if (image.lineErrorRaw() >= 0)
          throw new IllegalStateException("Line " + (image.lineErrorRaw() + 1) + " of the diagram: "
              + image.getDescription() + "\n" + plantUml);
        String drawn = Files.readString(image.getPngFile().toPath(), UTF_8);
        if (svg.toAbsolutePath().getParent() != null)
          Files.createDirectories(svg.toAbsolutePath().getParent());
        Files.writeString(svg, dark(drawn));
      } finally {
        ContainerImage.deleteRecursively(directory);
      }
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  /// The SVG with the colours of [#DARK] in its `defs`
  private static String dark(String svg) {
    String style = "<style type=\"text/css\">" + DARK + "</style>";
    if (svg.contains("<defs/>"))
      return svg.replaceFirst("<defs/>", "<defs>" + style + "</defs>");
    if (svg.contains("<defs>"))
      return svg.replaceFirst("<defs>", "<defs>" + style);
    throw new IllegalStateException("No defs in the SVG PlantUML drew");
  }

  /// What the components of the program create
  private record Model(
      List<DiagramModel.App> apps,
      List<DiagramModel.Database> databases,
      List<DiagramModel.Network> networks,
      List<DiagramModel.EventHubs> eventHubs,
      List<DiagramModel.EventHubsAccess> eventHubsAccess
  ) {}

  /// The settings of a stack, and which of them are secret
  private record Configuration(String project, String stack, Map<String, String> values, Set<String> secretKeys) {}

  /// Runs the program under mocks, and gathers what its components create
  private Model run() {
    Configuration configuration = this.configuration != null ? this.configuration : configuration(stack);
    DiagramModel.drawing = true;
    try {
      TestResult result = PulumiTestInternal.builder()
          .options(TestOptions.builder()
              .projectName(configuration.project())
              .stackName(configuration.stack())
              .preview(false)
              .build())
          .mocks(new DiagramMocks())
          .config(configuration.values(), configuration.secretKeys())
          .build()
          .runTest(program)
          .throwOnError();
      List<Resource> resources = result.resources();
      return new Model(
          // In the order the program creates them, whichever they are
          resources.stream()
              .<Output<DiagramModel.App>>mapMulti((r, apps) -> {
                if (r instanceof FunctionsApp app)
                  apps.accept(app.diagram());
                else if (r instanceof ContainerApp app)
                  apps.accept(app.diagram());
              })
              .map(PulumiTest::extractValue)
              .toList(),
          values(resources, SqlDatabase.class, SqlDatabase::diagram),
          values(resources, VirtualNetwork.class, VirtualNetwork::diagram),
          values(resources, EventHubs.class, EventHubs::diagram),
          values(resources, EventHubsAccess.class, EventHubsAccess::diagram)
      );
    } finally {
      DiagramModel.drawing = false;
      PulumiTest.cleanup();
    }
  }

  private static <R, T> List<T> values(List<Resource> resources, Class<R> type, Function<R, Output<T>> value) {
    return resources.stream()
        .filter(type::isInstance)
        .map(type::cast)
        .map(r -> PulumiTest.extractValue(value.apply(r)))
        .toList();
  }

  /// The configuration of the stack, or of the stack selected, with `pulumi` in the current directory
  private static Configuration configuration(String stack) {
    List<String> stackArguments = stack == null ? List.of() : List.of("--stack", stack);
    // The name of the stack, without its organization and project, if a backend gives them
    String name = pulumi(Stream.concat(Stream.of("stack", "--show-name"), stackArguments.stream()).toList()).strip();
    name = name.substring(name.lastIndexOf('/') + 1);
    JsonNode settings = JsonMapper.shared().readTree(pulumi(Stream.concat(
        Stream.of("config", "--json", "--show-secrets"), stackArguments.stream()).toList()));
    Map<String, String> values = new HashMap<>();
    Set<String> secretKeys = new HashSet<>();
    for (var setting : settings.properties()) {
      JsonNode value = setting.getValue().get("value");
      if (value != null)
        values.put(setting.getKey(), value.asString());
      if (setting.getValue().path("secret").asBoolean(false))
        secretKeys.add(setting.getKey());
    }
    return new Configuration(project(), name, values, secretKeys);
  }

  /// The name of the project, from `Pulumi.yaml` in the current directory
  private static String project() {
    Path file = Stream.of("Pulumi.yaml", "Pulumi.yml").map(Path::of).filter(Files::isRegularFile).findFirst()
        .orElseThrow(() -> new IllegalStateException("No Pulumi.yaml in " + Path.of("").toAbsolutePath()
            + ", which must be the directory of the project"));
    try {
      Matcher matcher = PROJECT_NAME.matcher(Files.readString(file, UTF_8));
      if (!matcher.find())
        throw new IllegalStateException("No name in " + file.toAbsolutePath());
      return matcher.group(1);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private static String pulumi(List<String> arguments) {
    List<String> command = Stream.concat(Stream.of("pulumi"), arguments.stream()).toList();
    try {
      Process process = new ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.INHERIT).start();
      String output = new String(process.getInputStream().readAllBytes(), UTF_8);
      if (process.waitFor() != 0)
        throw new IllegalStateException(String.join(" ", command) + " failed with " + process.exitValue());
      return output;
    } catch (IOException e) {
      throw new UncheckedIOException("Failed to run " + String.join(" ", command), e);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(e);
    }
  }

  /// The diagram of the model in PlantUML, with the nodes outside Azure
  private String plantUml(Model model) {
    var out = new StringBuilder();
    out.append("""
        ' A UML deployment diagram of a stack, drawn by deploy-azure's DeploymentDiagram from the Pulumi program. The
        ' icons in azure/ are Microsoft's Azure architecture icons, V25, from
        ' https://learn.microsoft.com/azure/architecture/icons/, whose terms permit their use, unchanged, in architecture
        ' diagrams and documentation.
        @startuml
        top to bottom direction
        skinparam defaultFontName sans-serif
        skinparam defaultTextAlignment center
        skinparam shadowing false
        skinparam linetype ortho
        skinparam backgroundColor transparent
        skinparam ArrowColor #666666
        skinparam node {
          BackgroundColor transparent
          BorderColor #8A8A8A
        }
        skinparam database {
          BackgroundColor transparent
          BorderColor #8A8A8A
        }
        skinparam queue {
          BackgroundColor transparent
          BorderColor #8A8A8A
        }
        skinparam note {
          BackgroundColor transparent
          BorderColor #8A8A8A
        }
        skinparam legend {
          BackgroundColor transparent
          BorderColor #8A8A8A
        }
        skinparam rectangle<<virtual network>> {
          BackgroundColor transparent
          BorderColor #8A8A8A
          FontStyle normal
        }
        skinparam rectangle<<subnet>> {
          BackgroundColor transparent
          BorderColor #8A8A8A
          BorderStyle dashed
          FontStyle normal
        }

        """);
    // The SQL servers and Event Hubs namespaces by the resource ids the applications are given, those of other stacks
    // included
    Map<String, Server> servers = new LinkedHashMap<>();
    for (DiagramModel.Database database : model.databases())
      servers.put(database.databaseId(), new Server(alias(database.name()), database.group(), database.server(),
          database.database(), false, database.virtualNetworkId()));
    for (DiagramModel.App app : model.apps())
      app.databaseId().ifPresent(id -> servers.computeIfAbsent(id, _ -> new Server(alias(SqlDatabase.serverName(id)),
          SqlDatabase.resourceGroup(id), SqlDatabase.serverName(id), SqlDatabase.databaseName(id), true,
          Optional.empty())));
    // The virtual networks by their resource ids, those of other stacks included
    Map<String, Network> networks = new LinkedHashMap<>();
    for (DiagramModel.Network network : model.networks())
      networks.put(network.virtualNetworkId(), new Network(alias(network.name()), network.network(), false));
    Stream.concat(
            model.apps().stream().map(DiagramModel.App::virtualNetworkId),
            servers.values().stream().map(Server::virtualNetworkId))
        .flatMap(Optional::stream)
        .forEach(id -> networks.computeIfAbsent(id, _ -> new Network(alias(VirtualNetwork.networkName(id)),
            VirtualNetwork.networkName(id), true)));
    Map<String, Namespace> namespaces = new LinkedHashMap<>();
    for (DiagramModel.EventHubs eventHubs : model.eventHubs())
      namespaces.put(eventHubs.namespaceId(), new Namespace(alias(eventHubs.name()), eventHubs.group(),
          eventHubs.namespace(), eventHubs.eventHubs(), false));
    for (DiagramModel.EventHubsAccess access : model.eventHubsAccess())
      namespaces.computeIfAbsent(access.namespaceId(), id -> new Namespace(
          alias(EventHubsAccess.namespaceName(id)), EventHubsAccess.resourceGroup(id),
          EventHubsAccess.namespaceName(id), List.of(), true));

    out.append("node \"Azure\" <<cloud>> as azure {\n");
    // The function apps outside a virtual network, laid out together with their Key Vault, as no box holds them, and
    // the Key Vaults of those in a network, which are reached at their public endpoints
    for (DiagramModel.App app : model.apps()) {
      String vault = "node \"<img:azure/Key-Vaults.svg{scale=1.5}>\\n**" + app.keyVault() + "**\" <<Key Vault>> as "
          + alias(app.name()) + "_vault\n";
      if (app.virtualNetworkId().isEmpty()) {
        out.append("  together {\n");
        functionApps(out, app, "    ");
        out.append("    ").append(vault).append("  }\n");
      } else {
        out.append("  ").append(vault);
      }
    }
    for (Namespace namespace : namespaces.values()) {
      out.append("  node \"<img:azure/Event-Hubs.svg{scale=2}>\\n**").append(namespace.name()).append("**")
          .append(otherStack(namespace.otherStack())).append("\" <<Event Hubs namespace>> as ")
          .append(namespace.alias());
      if (namespace.eventHubs().isEmpty()) {
        out.append('\n');
      } else {
        out.append(" {\n");
        for (int i = 0; i < namespace.eventHubs().size(); i++)
          out.append("    queue \"").append(namespace.eventHubs().get(i)).append("\" <<event hub>> as ")
              .append(namespace.alias()).append("_hub").append(i + 1).append('\n');
        out.append("  }\n");
      }
    }
    // Each virtual network as a boundary around its subnets, and each subnet around what is deployed into it
    for (Map.Entry<String, Network> entry : networks.entrySet()) {
      Network network = entry.getValue();
      Optional<String> id = Optional.of(entry.getKey());
      out.append("  rectangle \"<img:azure/Virtual-Networks.svg{scale=2}>\\n**").append(network.name())
          .append("**\\n").append(VirtualNetwork.ADDRESS_SPACE).append(otherStack(network.otherStack()))
          .append("\" <<virtual network>> as ").append(network.alias()).append(" {\n");
      for (Map.Entry<String, String> subnet : VirtualNetwork.subnets()) {
        var nodes = new StringBuilder();
        if (subnet.getKey().equals(VirtualNetwork.FUNCTIONS_SUBNET))
          for (DiagramModel.App app : model.apps())
            if (app.virtualNetworkId().equals(id))
              functionApps(nodes, app, "      ");
        if (subnet.getKey().equals(VirtualNetwork.PRIVATE_ENDPOINTS_SUBNET))
          for (Server server : servers.values())
            if (server.virtualNetworkId().equals(id))
              nodes.append("      node \"<img:azure/Private-Endpoints.svg{scale=1.5}>\\n").append(server.name())
                  .append("\" <<private endpoint>> as ").append(server.alias()).append("_endpoint\n");
        out.append("    rectangle \"<img:azure/Subnet.svg{scale=1.5}>\\n").append(subnet.getKey()).append("\\n")
            .append(subnet.getValue()).append("\" <<subnet>> as ").append(network.alias()).append('_')
            .append(alias(subnet.getKey()));
        if (nodes.isEmpty())
          out.append('\n');
        else
          out.append(" {\n").append(nodes).append("    }\n");
      }
      out.append("  }\n");
    }
    for (Server server : servers.values())
      out.append("  node \"<img:azure/SQL-Server.svg{scale=2}>\\n**").append(server.name()).append("**")
          .append(otherStack(server.otherStack())).append("\" <<SQL server>> as ").append(server.alias())
          .append(" {\n")
          .append("    database \"<img:azure/SQL-Database.svg{scale=2}>\\n**").append(server.database())
          .append("**\" <<database>> as ").append(server.alias()).append("_database\n")
          .append("  }\n");
    out.append("}\n\n");
    if (!outside.isBlank())
      out.append(outside.strip()).append("\n\n");

    for (DiagramModel.App app : model.apps())
      // A Key Vault beside its function app, or, for one in a virtual network, below it, which puts it just outside
      // the network rather than past its other subnets
      out.append(alias(app.name())).append(app.virtualNetworkId().isPresent() ? " -down-> " : " -right-> ")
          .append(alias(app.name())).append("_vault\n");
    for (DiagramModel.App app : model.apps())
      for (DiagramModel.App other : model.apps())
        if (other != app && app.environment().values().stream().anyMatch(v -> v.contains("//" + other.hostName())))
          out.append(alias(app.name())).append(" --> ").append(alias(other.name())).append(" : HTTPS\n");
    for (DiagramModel.App app : model.apps())
      app.databaseId().ifPresent(id -> {
        // An application in the network of the server's private endpoint reaches the server there
        Server server = servers.get(id);
        boolean privately = server.virtualNetworkId().isPresent()
            && server.virtualNetworkId().equals(app.virtualNetworkId());
        String target = server.alias() + (privately ? "_endpoint" : "");
        out.append(alias(app.name())).append(" --> ").append(target).append(" : TDS\n")
            .append(alias(app.name())).append("_provision --> ").append(target).append(" : TDS\n")
            .append(alias(app.name())).append("_migrate --> ").append(target).append(" : TDS\n");
      });
    for (Server server : servers.values())
      if (server.virtualNetworkId().isPresent())
        out.append(server.alias()).append("_endpoint --> ").append(server.alias()).append(" : Private Link\n");
    Set<String> appNames = new HashSet<>(model.apps().stream().map(DiagramModel.App::name).toList());
    for (DiagramModel.EventHubsAccess access : model.eventHubsAccess())
      if (appNames.contains(access.name()))
        out.append(alias(access.name())).append(" --> ").append(namespaces.get(access.namespaceId()).alias())
            .append(" : Kafka\n");

    for (Server server : servers.values()) {
      out.append("\nnote bottom of ").append(server.alias()).append('\n');
      if (server.virtualNetworkId().isPresent())
        out.append("  Public endpoint disabled\n  Private endpoint in ")
            .append(networks.get(server.virtualNetworkId().get()).name()).append('\n');
      else if (!server.otherStack())
        out.append("  Firewall: Azure services\n");
      out.append("  Microsoft Entra authentication only\nend note\n");
    }

    boolean functions = model.apps().stream().anyMatch(app -> !app.containerApp());
    boolean containers = model.apps().stream().anyMatch(DiagramModel.App::containerApp);
    out.append("\nlegend bottom\n")
        .append(wrap(legend(functions, containers, !servers.isEmpty(), !namespaces.isEmpty(), !networks.isEmpty())))
        .append("endlegend\n@enduml\n");
    return out.toString();
  }

  private record Server(
      String alias,
      String group,
      String name,
      String database,
      boolean otherStack,
      Optional<String> virtualNetworkId
  ) {}

  private record Network(String alias, String name, boolean otherStack) {}

  private record Namespace(String alias, String group, String name, List<String> eventHubs, boolean otherStack) {}

  /// Declares the function app of the application, and, if it has a database, those provisioning it and running its
  /// migrate admin process, or its container app
  private static void functionApps(StringBuilder out, DiagramModel.App app, String indent) {
    String alias = alias(app.name());
    if (app.containerApp()) {
      out.append(indent).append("node \"<img:azure/Container-Apps-Environments.svg{scale=2}>\\n**").append(app.name())
          .append("**\\n----\\n<<artifact>> ").append(artifact(app.image())).append("\" <<container app>> as ")
          .append(alias).append('\n');
      return;
    }
    out.append(indent).append("node \"<img:azure/Function-Apps.svg{scale=2}>\\n**").append(app.name())
        .append("**\\n----\\n<<artifact>> ").append(artifact(app.image())).append("\" <<function app>> as ")
        .append(alias).append('\n');
    if (app.databaseId().isPresent()) {
      out.append(indent).append("node \"<img:azure/Function-Apps.svg{scale=2}>\\n**").append(app.name())
          .append("-provision**\\n----\\n<<artifact>> ").append(artifact(app.provisionImage().orElseThrow()))
          .append("\" <<function app>> as ").append(alias).append("_provision\n");
      out.append(indent).append("node \"<img:azure/Function-Apps.svg{scale=2}>\\n**").append(app.name())
          .append("-migrate**\\n----\\n<<artifact>> ").append(artifact(app.image()))
          .append(" migrate\" <<function app>> as ").append(alias).append("_migrate\n");
    }
  }

  /// The line of the label of a node of another stack that says so
  private static String otherStack(boolean otherStack) {
    return otherStack ? "\\n//of another stack//" : "";
  }

  /// @param functions whether there are function apps
  /// @param containers whether there are container apps
  private static String legend(boolean functions, boolean containers, boolean tds, boolean kafka, boolean network) {
    String apps = functions && containers ? "function apps or container app" : containers ? "container app"
        : "function apps";
    String paths = "HTTPS paths reach the URL of a " + (containers ? functions ? "function app or container app"
        : "container app" : "function app") + (tds ? ", TDS paths the SQL server on port 1433" : "")
        + (kafka ? ", Kafka paths the Event Hubs namespace on port 9093" : "") + ".";
    String reach = network
        ? "A path leads from the node that connects. A function app in a subnet of a virtual network sends its "
            + "outbound traffic through the subnet, and a TDS path to a private endpoint stays in the network, which "
            + "resolves the server's name to the endpoint. The other paths reach public endpoints. "
        : "A path leads from the node that connects, to a public endpoint: there is no virtual network. ";
    List<String> own = Stream.of(
            tds ? "SQL server" : null, network ? "virtual network" : null, kafka ? "Event Hubs namespace" : null)
        .filter(Objects::nonNull).toList();
    String groups = " The " + apps + " of an application and its Key Vault are in a resource group of their own"
        + (own.isEmpty() ? "" : ", and so is each " + (own.size() == 1 ? own.getFirst()
            : String.join(", ", own.subList(0, own.size() - 1)) + " and " + own.getLast())) + ".";
    String functionArtifacts = !functions ? "" : " The artifact of a function app is the deployment package built from "
        + "the image of its name, which the Functions host runs as a custom handler, with the secrets it reads from the "
        + "Key Vault beside it" + (tds ? ", or, marked migrate, the package running the migrate admin process from the "
        + "image, or the package provisioning the database, from the image of deploy-azure, which runs as the server's "
        + "administrator. The deploying machine calls these two, and is the only one let through to them" : "") + ".";
    String containerArtifacts = !containers ? "" : " The artifact of a container app is the image of its name, which "
        + "it runs as it is, in a Container Apps environment of its own, with the secrets it reads from the Key Vault "
        + "beside it.";
    return reach + paths + groups + functionArtifacts + containerArtifacts;
  }

  /// The text in lines of at most 120 characters
  private static String wrap(String text) {
    var out = new StringBuilder();
    var line = new StringBuilder();
    for (String word : text.split(" ")) {
      if (!line.isEmpty() && line.length() + 1 + word.length() > 120) {
        out.append("  ").append(line).append('\n');
        line.setLength(0);
      }
      if (!line.isEmpty())
        line.append(' ');
      line.append(word);
    }
    return out.append("  ").append(line).append('\n').toString();
  }

  /// The name of the artifact built from the image: the last part of its repository, without the registry, the tag or
  /// the digest, as in `hello-world-api` for `ghcr.io/the-backend-project/hello-world-api@sha256:...`
  static String artifact(String image) {
    String repository = image.contains("@") ? image.substring(0, image.indexOf('@')) : image;
    repository = repository.substring(repository.lastIndexOf('/') + 1);
    return repository.contains(":") ? repository.substring(0, repository.indexOf(':')) : repository;
  }

  /// The alias of a node in PlantUML
  private static String alias(String name) {
    return name.replaceAll("[^A-Za-z0-9]", "_");
  }

  /// Mocks giving each resource its logical name as its name, the resource ids the components parse, and the outputs
  /// the components read, such as the host name of a function app
  private static final class DiagramMocks implements Mocks {

    private final AtomicInteger suffixes = new AtomicInteger();

    @Override
    public CompletableFuture<ResourceResult> newResourceAsync(ResourceArgs args) {
      Map<String, Object> outputs = new HashMap<>(args.inputs);
      // An identity is given in a shape other than the one it is read in
      outputs.remove("identity");
      outputs.putIfAbsent("name", args.name);
      String name = String.valueOf(outputs.get("name"));
      String group = String.valueOf(args.inputs.get("resourceGroupName"));
      String id = "/subscriptions/0/resourceGroups/" + group + "/providers/" + switch (args.type) {
        case "azure-native:sql:Database" -> "Microsoft.Sql/servers/" + args.inputs.get("serverName") + "/databases/"
            + name;
        case "azure-native:eventhub:Namespace" -> "Microsoft.EventHub/namespaces/" + name;
        case "azure-native:network:VirtualNetwork" -> "Microsoft.Network/virtualNetworks/" + name;
        default -> args.type + "/" + name;
      };
      switch (args.type) {
        // Distinct, so that the URL of one application isn't part of that of another
        case "random:index/randomString:RandomString" ->
            outputs.put("result", "%08d".formatted(suffixes.incrementAndGet()));
        case "azure-native:web:WebApp" -> {
          outputs.put("defaultHostName", name + ".azurewebsites.net");
          outputs.put("identity", Map.of("type", "SystemAssigned, UserAssigned", "principalId", name));
        }
        case "azure-native:managedidentity:UserAssignedIdentity" -> {
          outputs.put("clientId", name);
          outputs.put("principalId", name);
          outputs.put("tenantId", "0");
        }
        case "azure-native:keyvault:Vault" -> outputs.put("properties", Map.of(
            "tenantId", "0", "sku", Map.of("family", "A", "name", "standard"),
            "vaultUri", "https://" + name + ".vault.azure.net/"));
        case "azure-native:keyvault:Secret" -> outputs.put("properties", Map.of(
            "secretUriWithVersion", "https://" + args.inputs.get("vaultName") + ".vault.azure.net/secrets/" + name
                + "/0"));
        case "azure-native:storage:StorageAccount" ->
            outputs.put("primaryEndpoints", Map.of("blob", "https://" + name + ".blob.core.windows.net/"));
        case "azure-native:applicationinsights:Component" -> outputs.put("connectionString", name);
        case "azure-native:operationalinsights:Workspace" -> outputs.put("customerId", name);
        case "azure-native:app:ManagedEnvironment" -> outputs.put("defaultDomain", name + ".azurecontainerapps.io");
        case "azure-native:app:ContainerApp" -> {
          // The host name of the container app is its name in the default domain of its environment, of the same name
          String environment = String.valueOf(args.inputs.get("managedEnvironmentId"));
          @SuppressWarnings("unchecked")
          Map<String, Object> configuration = new HashMap<>((Map<String, Object>) args.inputs.get("configuration"));
          configuration.put("ingress", Map.of("fqdn", name + "." + environment.substring(environment.lastIndexOf('/') + 1)
              + ".azurecontainerapps.io"));
          outputs.put("configuration", configuration);
        }
        default -> {}
      }
      return CompletableFuture.completedFuture(ResourceResult.of(Optional.of(id), outputs));
    }

    /// The results of the functions the components call, which the diagram shows nothing of
    @Override
    public CompletableFuture<Map<String, Object>> callAsync(CallArgs args) {
      return CompletableFuture.completedFuture(Map.of(
          "tenantId", "0",
          "subscriptionId", "0",
          "objectId", "0",
          "clientId", "0",
          "fullyQualifiedDomainName", "server.database.windows.net",
          "primarySharedKey", "0",
          "primaryConnectionString", "Endpoint=sb://namespace.servicebus.windows.net/"));
    }

  }

}
