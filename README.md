# deploy-azure

deploy-azure is a [Pulumi](https://www.pulumi.com) program written in Java, which deploys an application to
[Azure Functions](https://learn.microsoft.com/azure/azure-functions/) on the Flex Consumption plan with a serverless
Azure SQL database, or without a database. Both scale to zero: you pay for the function app only while it handles
requests, and for the database's compute only while it has connections. An application without a database may run on
[Azure Container Apps](https://learn.microsoft.com/azure/container-apps/) instead, which runs its image as it is (see
[Container Apps](#container-apps)). Its components `FunctionsApp` and `ContainerApp` are also a library, for a Pulumi
program of your own (see [Using the component](#using-the-component)), and the components draw a deployment diagram of
what a stack creates (see [The deployment diagram](#the-deployment-diagram)).

Any application can be deployed that does what is described in
[What an application has to do](#what-an-application-has-to-do): a container image serving HTTP, the environment
variables it reads, a migrate admin process, and the lines it writes for monitoring. The
[apps](https://the-backend-project.github.io/backend/apps/) of [the backend project](https://github.com/the-backend-project/backend)
do, such as its hello world demo and the [identity provider](https://github.com/the-backend-project/identity-provider). The tests of this repository deploy a test application which
does that for an application without a database, and no more (see [Building and testing](#building-and-testing)).

## What is deployed

This is what is deployed to Azure Functions, the default. What is deployed to Container Apps is described in
[Container Apps](#container-apps).

The application's resources are created in a resource group of their own. Those marked † are created only for an
application with a database, which is configured with `database` (see [The database](#the-database)). Those marked ‡ may be shared by several applications, each deployed by a stack of its own, and are created by the stack
unless it is given those of another stack (see [Sharing a database](#sharing-a-database) and
[The virtual network](#the-virtual-network)):

- ‡ An Azure SQL server with a serverless database, in a resource group of their own, and a firewall rule letting
  through Azure services, or, in a virtual network, a private endpoint in it and no public endpoint instead. The server
  allows [Microsoft Entra authentication](https://learn.microsoft.com/azure/azure-sql/database/authentication-aad-overview)
  only, so there are no passwords. Its administrator is a user-assigned managed identity of its own, `sql-administrator`
  in its resource group (see [The server administrator](#the-server-administrator)). Each application has a schema, a
  role and users of its own in the database.
- A function app on the Flex Consumption plan, with a storage account for the Functions host and the deployment
  package, which the app accesses with its system-assigned managed identity.
- A user-assigned managed identity, which the application reads its secrets as, and logs in to the database as.
- A Key Vault, which keeps the secret environment variables of the application, `secretEnvironment`. The app settings
  of the function app are [Key Vault references](https://learn.microsoft.com/azure/app-service/app-service-key-vault-references)
  to them, which the Functions host resolves with the user-assigned identity. See [Secrets](#secrets).
- † Another user-assigned managed identity, which the migrate admin process logs in to the database as.
- † Another function app on the Flex Consumption plan, with a storage account of its own, which provisions the
  database, from a package built from the image of deploy-azure's `ProvisionDatabase`, not from the application's. It
  has the identity of the server administrator, and lets only the deploying machine through. See
  [Provisioning in Azure](#provisioning-in-azure).
- † Another function app on the Flex Consumption plan, with a storage account of its own, which runs the migrate admin
  process from a package built from the image, once for each image. It has the identity of the migrate admin process,
  not that of the application, and lets only the deploying machine through. See
  [The migrate admin process in Azure](#the-migrate-admin-process-in-azure).
- Application Insights with a Log Analytics workspace, which collects what the application writes to stdout.
- Alert rules in Azure Monitor on the [lines the application writes for monitoring](#the-lines-for-monitoring), one for
  each of the severities warning, error and critical, and an action group which sends the alerts by email, if there
  are addresses to send them to.
- Optionally, an Event Hubs namespace with event hubs, which the application produces records to and consumes records
  from with the Kafka protocol, in a resource group of its own. See [Kafka on Event Hubs](#kafka-on-event-hubs).
- ‡ Optionally, a virtual network, which the function apps send their outbound traffic through, and reach the
  database in, in a resource group of its own. See [The virtual network](#the-virtual-network).

Deploying then runs three steps:

1. Deploys the package provisioning the database to its function app, and provisions the database there, as the
   server administrator: contained database users for the managed identities of the application and of the migrate
   admin process, named after the application, and the role which the migrate admin process grants access to the
   schema. This is the counterpart of the `database/init-*.sql` of the apps for local runs.
2. Deploys the package of the migrate admin process to its function app, and runs the migrate admin process there, as
   its managed identity.
3. Deploys the application to the function app.

The deploying machine calls the functions of the first two steps, waits for them to answer, and prints what they did.
It never connects to the database itself. Only the first step logs in as the server administrator, and it runs nothing
from the application's image. Code from the image, which is built from its dependencies, never runs with the rights of
the administrator: the migrate admin process may only create schemas and tables, see [who runs what](#who-runs-what).

Each step runs again when its inputs change, so a new image is migrated and deployed by running `pulumi up` again. For
an application without a database, deploying runs the last step only.

The application runs as a [custom handler](https://learn.microsoft.com/azure/azure-functions/functions-custom-handlers),
a web server to which the Functions host proxies every request. Flex Consumption does not run container images, so
the deployment package is built from the file system of the image: the executable along with the C library it is
linked with, and a launcher script which passes the port the Functions host chooses on to the application in `PORT`.

Each function app uploads its package to a storage account of its own, with a role on the account that the same
deployment assigns. Azure may take minutes to apply a new role assignment, so the deploying machine repeats the upload,
`az functionapp deployment source config-zip`, every 10 seconds for up to 5 minutes while the storage account refuses
it with 403, and fails with the last error after that. Any other error fails the upload at once.

## What an application has to do

This is what the deployment relies on an application to do, and all it relies on. The test application in
[`src/test/app`](src/test/app) does this for an application without a database, and the tests deploy it (see
[Building and testing](#building-and-testing)).

### The image

The application is a container image for `linux/amd64`, whose entry point, with an absolute path to the executable,
serves HTTP on the port in the environment variable `PORT`. Flex Consumption doesn't run container images, so the
deployment builds a package from the file system of the image, and runs the entry point outside a container, as a
custom handler. The executable must therefore run on its own, with only what is in the image: it is linked statically,
or dynamically against a C library which the image holds along with its dynamic loader (`ld-linux-*.so*` or
`ld-musl-*.so*`), which the package then runs it with. An image built from `scratch` with a native executable linked
with glibc, and glibc copied in, as the apps of the backend project are, does. The application is run with the entry
point and the image's `Cmd`, as `docker run` runs the image without arguments.

On [Container Apps](#container-apps), the image runs as it is, in a container, so the executable doesn't have to run
outside one. The image must be in a registry, which the container app pulls it from.

### The environment

The deployment sets these environment variables:

| Variable | Set to |
|---|---|
| `PORT` | The port to serve HTTP on. Set for the application, not the migrate admin process. On Container Apps, `8080`. |
| `DATABASE_HOST` | The host name of the Azure SQL server |
| `DATABASE_NAME` | The name of the database |
| `DATABASE_SCHEMA` | `databaseSchema` of the configuration, which is required for an application with a database, so that applications sharing a database each keep to a schema of their own |
| `DATABASE_AUTHENTICATION` | `ActiveDirectoryManagedIdentity`: log in to the database with an access token of a managed identity, for the resource `https://database.windows.net/` (see [Microsoft Entra authentication](#microsoft-entra-authentication)) |
| `DATABASE_USER` | The client id of the managed identity to log in as, one for the application and another for the migrate admin process. Both run in Azure Functions, which gives them the tokens of the identity (see [Tokens in the application](#tokens-in-the-application)). |
| `DATABASE_ROLE` | The role which the migrate admin process grants access to the schema, and which the application's user is member of. Set for the migrate admin process, not the application. |

The variables `DATABASE_*` are set only for an application with a database, and there are no passwords. The others are
those of the configuration: `environment` and `urlEnvironment` for both, `secretEnvironment` for the application only,
and the Kafka settings of [Kafka on Event Hubs](#kafka-on-event-hubs). Which of them an application reads is its own.

### The migrate admin process

For an application with a database, running the entry point with the arguments in `migrateArgs`, `migrate` by default,
is the migrate admin process: these arguments replace the image's `Cmd`. It creates or updates the schema and its
tables, grants the role in `DATABASE_ROLE` access to them, and exits, with status 0 if it succeeded, as the deployment
fails otherwise. It is run again with each new image, so it must be idempotent. It logs in as a user which may create
schemas and tables and nothing else, and which owns the schemas it creates, which lets it grant access to them. It must
not need more, such as creating users or roles.

### The lines for monitoring

The application writes its events for monitoring to stdout, one JSON object on a line of its own, which the Functions
host collects as traces in Application Insights, and Container Apps as console logs in a Log Analytics workspace. The [alerts](#what-is-deployed) count the lines whose field `severity`
is `WARNING`, `ERROR` or `CRITICAL`, by `entityType` and `eventType`:

| Field | Value |
|---|---|
| `severity` | `INFO`, `WARNING`, `ERROR` or `CRITICAL`, upper case. Lines of severity `INFO` are not counted. |
| `entityType` | A string: the type of the entity the event happened to. May be left out, e.g. for a failure of no event, which is counted under `-`. |
| `eventType` | A string: the type of the event. May be left out as `entityType`. |
| `entityId` | A string: the id of the entity |
| `eventNumber` | A number: the event's number in the entity's log |
| `correlationId` | A string, which tells what the event belongs to, e.g. a request |
| `message` | A string, which says what happened |

The alerts show `entityId`, `eventNumber`, `correlationId` and `message`, which may be left out too. Other fields, such
as `time`, are kept in the line, and the application may write other lines too, which are not JSON objects, or have no
such severity:

```json
{"time":"2026-12-15T12:00:00Z","severity":"ERROR","message":"Attempts exhausted on Notification 9f0c5a2e-…","entityType":"Notification","entityId":"9f0c5a2e-…","eventNumber":7,"eventType":"Attempts exhausted","correlationId":"SYS-1234"}
```

[`event-lines.jsonl`](src/test/resources/event-lines.jsonl) has more examples, which the tests check the alerts against.
The apps of the backend project write these lines with its `JsonLinesListener` (see
[Monitoring](https://the-backend-project.github.io/backend/monitoring/)).

## Requirements

- Java 25 and Maven 3.9 or later
- [Docker](https://docs.docker.com/get-docker/), to pull or build the image, and build the deployment packages from it,
  and to pull the image provisioning the database
- `curl`, which calls the functions provisioning the database and running the migrate admin process
- The [Pulumi CLI](https://www.pulumi.com/docs/iac/download-install/)
- The [Azure CLI](https://learn.microsoft.com/cli/azure/install-azure-cli), logged in with `az login` to a subscription
  where you may create role assignments, for example as Owner. Pulumi uses the same login. It doesn't log in to the
  database: the server's administrator is a managed identity, which the deployment assigns to the function app
  provisioning the database, so any principal with these rights may deploy a stack.
- The resource providers of the deployed resources registered in the subscription. A new subscription has none of them,
  and registering them is free:

  ```shell
  for namespace in Microsoft.Sql Microsoft.Web Microsoft.Storage Microsoft.KeyVault Microsoft.ManagedIdentity \
      Microsoft.OperationalInsights Microsoft.Insights \
      Microsoft.EventHub Microsoft.Network Microsoft.App; do
    az provider register --namespace "$namespace" --wait
  done
  ```

## Regions

The region is set with `azure-native:location`, and must support these:

- **Flex Consumption with the `custom` runtime.** `az functionapp list-flexconsumption-locations` lists the regions
  with Flex Consumption, and `az functionapp list-flexconsumption-runtimes --location <region> --runtime custom` shows
  whether one has the runtime. See also
  [the regions supporting Flex Consumption](https://learn.microsoft.com/azure/azure-functions/flex-consumption-how-to#view-currently-supported-regions).
- **Creating Azure SQL servers, for your subscription.** Azure restricts this per subscription and region, and new
  subscriptions are restricted in many regions, popular ones in particular. The deployment then fails when creating
  the server, with `ProvisioningDisabled` and "Provisioning is restricted in this region". Check a region before
  deploying:

  ```shell
  az rest --method get --url "https://management.azure.com/subscriptions/$(az account show --query id --output tsv)/providers/Microsoft.Sql/locations/<region>/capabilities?api-version=2021-11-01" \
    --query "[status, reason]" --output tsv
  ```

  `Available` means servers can be created. `Visible`, with a reason, means they can't, unless a support request of
  the type "Service and subscription limits" lifts the restriction.

- **Capacity for new Container Apps environments**, for an application on [Container Apps](#container-apps). Azure
  limits the capacity of a region as a whole, and when it is short the deployment fails when creating the environment,
  with `ManagedEnvironmentCapacityHeavyUsageError`, or the environment never finishes being created. Microsoft gives no
  time to retry after, and quota doesn't help (see [heavy usage](https://aka.ms/aca/heavyuse)). Environments which
  already exist aren't affected. `swedencentral` has been short for months, on and off since 2026-10. Set
  `containerAppLocation` to put the container app and its resources in another region, such as `uksouth` or
  `francecentral`, while the rest of the stack stays in `azure-native:location`.

As an example, a new subscription checked on 2026-11-13 could create servers in `swedencentral`, `germanywestcentral`
and `francecentral`, but not in `northeurope`, `westeurope`, `norwayeast`, `uksouth` or `eastus2`. All of these have
Flex Consumption. The restrictions differ between subscriptions and change over time, so check your own.

The deployment has been tested in `swedencentral`.

## Deploying the hello world demo

A [release](https://github.com/the-backend-project/backend/releases) of the backend project, from 0.6.0 on, publishes
the image of the [demo](https://the-backend-project.github.io/backend/hello-world/) for the platform Azure Functions
runs on, as `ghcr.io/the-backend-project/hello-world-api` (see
[the images of a release](https://the-backend-project.github.io/backend/deployment/#the-images-of-a-release)). Pin
it by its digest, which the summary of the release's run of the workflow
[Publish package to GitHub Packages](https://github.com/the-backend-project/backend/actions/workflows/maven-deploy.yml)
lists, as a tag can be pushed again. The images are public, so pulling them needs no login.

Build the Pulumi program, in a checkout of this repository:

```shell
mvn package -DskipTests
```

Then, in the same directory, create a stack, configure it, and deploy:

```shell
pulumi stack init hello-world
pulumi config set azure-native:location swedencentral
pulumi config set image ghcr.io/the-backend-project/hello-world-api@sha256:<digest>
pulumi config set database true
pulumi config set databaseSchema hello_world
pulumi config set databaseRole HelloWorld
pulumi up
```

Choose a region as described in [Regions](#regions). The deployment pulls the image for `linux/amd64` if it isn't in
the local Docker engine, also on an arm64 machine. When done, `pulumi stack output url` is the address of the demo.
`pulumi destroy` deletes everything again. To deploy another release, set `image` to its digest and run `pulumi up`
again, which migrates the database and deploys the new image.

### Building the image yourself

Instead of a published image, build one for the platform Azure Functions runs on, in a checkout of
[the backend project](https://github.com/the-backend-project/backend), such as of a commit no release has:

```shell
docker build --platform linux/amd64 -f modules/apps/hello-world/api/Dockerfile -t hello-world-api .
```

and set `image` to it, with `pulumi config set image hello-world-api`. On an arm64 machine, such as a Mac with Apple
Silicon, the build is emulated, and the native image takes long to build: around 50 minutes with QEMU emulation, even
with `--build-arg NATIVE_IMAGE_OPTS=-Ob`, which builds a less optimized image faster. Emulating with Rosetta instead,
if your Docker supports it, e.g. in the virtual machine settings of Docker Desktop or Rancher Desktop, should be
considerably faster. Building on an amd64 machine avoids emulation altogether. A new image built with the same tag is
deployed by running `pulumi up` again.

## Deploying the identity provider

The [identity provider](https://github.com/the-backend-project/identity-provider), in a repository of its own, is
deployed the same way, with its issuer set to the URL of the function app, and its signing keys and bootstrap client
kept as secrets in the stack configuration. A
[release](https://github.com/the-backend-project/identity-provider/releases) of the identity provider publishes its
image as `ghcr.io/the-backend-project/identity-provider-api`, which is pinned by digest as above: the summary of the
release's run of its workflow
[Release](https://github.com/the-backend-project/identity-provider/actions/workflows/release.yml) lists the digest. With the
Pulumi program built as above, in a checkout of this repository:

```shell
image=ghcr.io/the-backend-project/identity-provider-api@sha256:<digest>
pulumi stack init identity-provider
pulumi config set azure-native:location swedencentral
pulumi config set image "$image"
pulumi config set database true
pulumi config set databaseSchema identity_provider
pulumi config set databaseRole IdentityProvider
pulumi config set --path 'urlEnvironment[0]' ISSUER
docker run --rm --platform linux/amd64 "$image" generate-key | tr -d '\n' \
  | pulumi config set --secret --path secretEnvironment.SIGNING_KEYS
pulumi config set --secret --path secretEnvironment.BOOTSTRAP_CLIENT_ID admin
openssl rand -hex 32 | tr -d '\n' | pulumi config set --secret --path secretEnvironment.BOOTSTRAP_CLIENT_SECRET
pulumi up
```

and get a token for the bootstrap client:

```shell
curl -u "admin:$(pulumi config get --path secretEnvironment.BOOTSTRAP_CLIENT_SECRET)" \
  -d grant_type=client_credentials "$(pulumi stack output url)token"
```

Other [settings](https://github.com/the-backend-project/identity-provider/blob/main/docs/identity-provider.md#configuration)
of the identity provider, such as `TOKEN_AUDIENCE` and `UPSTREAM_ISSUER`, are set in `environment`,
secrets such as `UPSTREAM_CLIENT_SECRET` in `secretEnvironment`, and clients to import in `CLIENTS`, as the function app
has no file for `CLIENTS_FILE`. The bootstrap client id is not secret, but is in
`secretEnvironment` along with its secret, as the identity provider requires both or none, also when it migrates. To rotate the signing keys, set `SIGNING_KEYS` again and
run `pulumi up`, which restarts the identity provider with the new keys.

To deploy a release by its version rather than by a digest, set `imagePackage` to `identity-provider-api` and
`registry` to `ghcr.io/the-backend-project` instead of `image`, and `release` to the version, or leave it out for the latest
release (see [Deploying a release](#deploying-a-release)). The digest is looked up when `pulumi up` runs.

To build the image yourself instead, as for [the demo](#building-the-image-yourself), in a checkout of
[the identity provider](https://github.com/the-backend-project/identity-provider), set `image` to
`identity-provider-api` above. Maven builds the jars first, as it gets the backend libraries from GitHub Packages with
your token (see [Building](https://github.com/the-backend-project/identity-provider#building) in its README), and the
image is built from them:

```shell
mvn package -DskipTests
docker build --platform linux/amd64 -f api/Dockerfile -t identity-provider-api .
```

## Deploying another application

Another application is deployed the same way, as long as it does what is described in
[What an application has to do](#what-an-application-has-to-do).

Other environment variables are set with `environment`, secret ones with `secretEnvironment`, and those which are to
hold the URL of the application with `urlEnvironment`. Use one stack per application and environment, and pick a
`name` for each, as names of Azure SQL servers and function apps must be globally unique. Pulumi adds a random suffix.

### The database

An application has no database unless its stack sets `database`, along with the schema of the application's tables and
the role the migrate admin process grants access to them, which are required:

```sh
pulumi config set database true
pulumi config set databaseSchema hello_world
pulumi config set databaseRole HelloWorld
```

The schema is the one the application uses by default, as the apps of the backend project take it from
`DATABASE_SCHEMA`: `hello_world` for the hello world demo, for example. The deployment provisions this schema and role
only, as the database may be shared with other applications.

The stack then creates a database server and a database, and exports the resource id of the database as
`databaseId`, unless it is given that of another stack. A stack without a database creates neither.

### Sharing a database

Several applications, such as those
of [ncpeh-demo](https://github.com/the-backend-project/ncpeh-demo), can share it instead: the stack of one creates
it, and the stacks of the others set `databaseId` to its output, as with [Event Hubs](#kafka-on-event-hubs).

```shell
pulumi config set database true
pulumi config set databaseId "$(pulumi stack output databaseId --stack <first stack>)"
pulumi config set databaseSchema portal
pulumi config set databaseRole Portal
```

Each application keeps a schema, a role, users and managed identities of its own in the shared database, as the apps
do in a shared local database, so give each a `databaseSchema` and a `databaseRole` no other application uses. Its
users are named after the application, its `name`, and its provisioning and its migrate admin process run in function
apps of its own. The function app provisioning the database is assigned the server's administrator, the managed
identity in the database's resource group, by each stack, which finds it there from `databaseId`. The settings of the
database itself, from `databaseCollation` to `databaseMaxSize`, are those of the stack which creates it, and are
ignored by the others. The stack which created the database must be destroyed last, as destroying it deletes it, and
with it the data of every application.

Sharing saves the storage of a database for every application but one, which is
billed by its maximum size, 32 GB unless `databaseMaxSize` says otherwise. A request which goes through several
applications wakes one database instead of one for each, and one free database (`databaseUseFreeLimit`), whose
monthly allowance is spent by every application using it, can then serve all of them. What it costs is in [Limitations](#limitations).

### An application without a database

An application which doesn't keep state in a database, such as a stub of another service, has no migrate admin
process: run with `migrate`, its entry point would serve HTTP instead, and the deployment would wait for it to exit
until it gives up. Deploy it without a database, by leaving `database` out or setting it to `false`.

The stack then has none of the resources marked † or ‡ in [What is deployed](#what-is-deployed): no database server,
database, managed identity of the migrate admin process, or function apps provisioning the database and running the
migrate admin process.
The function app has no `DATABASE_*` app settings, the package is deployed without a
migration, and the stack has no outputs `databaseServer` and `databaseName`. The settings of the database, from
`migrateArgs` to `databaseId`, `deployerIp` and `provisionImage` in [Configuration](#configuration), are ignored.

### The virtual network

By default, the function apps reach the database server at its public endpoint, which its firewall rule for Azure
services lets through: the resources of every Azure customer, not only the stack's. With `virtualNetwork`, the stack
creates a virtual network instead, which only the stack's own function apps reach the database in:

```shell
pulumi config set virtualNetwork true
```

The stack then creates, in a resource group of its own, and exports as `virtualNetworkId`:

- **A virtual network**, `10.0.0.0/16`, with two subnets.
- **A subnet for the function apps**, `functions`, `10.0.0.0/22`, delegated to `Microsoft.App/environments`, which
  the function apps of the application, of its provisioning and of its migrate admin process are integrated with
  ([virtual network integration](https://learn.microsoft.com/azure/azure-functions/flex-consumption-plan#virtual-network-integration)).
  A function app on Flex Consumption sends all its outbound traffic through it. It keeps reaching the internet, as a
  delegated subnet keeps the outbound access of its service, so it needs no NAT gateway. Each instance of a function
  app takes an address of the subnet, which has room for a thousand.
- **A subnet for private endpoints**, `private-endpoints`, `10.0.4.0/24`.
- **A private DNS zone**, `privatelink.database.windows.net`, linked to the network.

A database the stack creates then gets a
[private endpoint](https://learn.microsoft.com/azure/azure-sql/database/private-endpoint-overview) in the subnet of
private endpoints, which the private DNS zone resolves the host name of the server to, in the network only. The
server's public endpoint is disabled (`publicNetworkAccess: Disabled`), with no firewall rules, so it takes connections
from the network only: from the stack's function apps. Nothing outside Azure reaches the database, not even the
deploying machine, which calls the function app provisioning it instead (see [Who runs what](#who-runs-what)). The
applications don't notice: `DATABASE_HOST` is the same host name, which resolves to the private endpoint in the
network. Azure doesn't let an endpoint change the server it connects to, so a server that is replaced takes a new
endpoint.

Other stacks join the network by setting `virtualNetworkId` to its output, as with a shared database:

```shell
pulumi config set virtualNetworkId "$(pulumi stack output virtualNetworkId --stack <first stack>)"
```

The function apps of all the applications then share the subnet of function apps. A database is given its private
endpoint by the stack which creates it, so a stack sharing the network and the database creates neither. Applications
sharing a database with a private endpoint must all be in its network: the server lets no other function app through.
An application in the network reaches a database without a private endpoint at its public endpoint, as before. The
stack which created the network must be destroyed after those integrated with it.

The network takes the database off the public network for Azure, but not the rest: the function apps keep their public
HTTPS endpoints, which callers outside Azure need, and the Key Vaults, storage accounts and Event Hubs namespaces
keep theirs, protected by Microsoft Entra authentication and Azure RBAC, or, for Event Hubs, the keys of its
authorization rules. Private endpoints for them are possible, at a price each (see below), and not set up.

**What it costs.** The virtual network, its subnets and the integration of the function apps cost nothing. The
private endpoint costs $0.01 an hour, about $7.30 a month, and $0.01 for each GB through it each way, and the private
DNS zone $0.50 a month and $0.40 for each million queries. A stack with the network and a database, or the stacks
sharing them, pay about $8 a month more than without. These are the pay-as-you-go list prices in US dollars for
`swedencentral` in December 2026, from the
[Retail Prices API](https://learn.microsoft.com/rest/api/cost-management/retail-prices/azure-retail-prices).

## Container Apps

Flex Consumption doesn't run container images, so the deployment builds a package from the file system of the image
and runs its entry point outside a container. That suits the apps of the backend project, but not an application which

- starts processes of its own, which get the host's dynamic loader and C library rather than the image's, or
- is bound by CPU, as an instance of Flex Consumption has 1 vCPU at 2048 MB, or 2 at 4096 MB, and the instance memory
  is billed whether the application needs it or not.

With `hosting` set to `containerApps`, the stack deploys the application to
[Azure Container Apps](https://learn.microsoft.com/azure/container-apps/) instead, which runs the image as it is, in a
container, and scales to zero as Flex Consumption does:

```shell
pulumi config set hosting containerApps
pulumi config set image ghcr.io/example/engine:1.0
pulumi config set cpu 2
```

The stack then creates, in the resource group of the application:

- **A Container Apps environment** with
  [workload profiles](https://learn.microsoft.com/azure/container-apps/workload-profiles-overview), of which it has
  only the Consumption profile, which has no base fee, and which logs what the container app writes to stdout to a Log
  Analytics workspace.
- **A container app**, named after the application, from the image, pulled from its registry by its digest. Its ingress
  is external, HTTPS only, to the port `8080`, which the application is given in `PORT`. It scales by the number of
  concurrent requests, 10 a replica, from no replicas to `maximumInstanceCount`. Each replica has `cpu` vCPUs, from 0.25
  to 4 in steps of 0.25, and 2 GiB of memory for each, the one combination the Consumption profile has for a number of
  vCPUs. `instanceMemory` isn't used.
- **The user-assigned managed identity and the Key Vault**, as for a function app. The secrets of the container app
  refer to the secrets of the vault, which it reads with the identity (see [Secrets](#secrets)), and the application
  gets the tokens of the identity as on Azure Functions (see [Tokens in the application](#tokens-in-the-application)).
- **The alert rules** on [the lines for monitoring](#the-lines-for-monitoring), on the console logs of the workspace,
  `ContainerAppConsoleLogs_CL`, rather than the traces of Application Insights. The environment creates that table when
  it first sends logs to the workspace, after the rules are created, and Azure Monitor rejects a rule whose query names
  a table it can't find. So the rules read the table through `union isfuzzy=true` with an empty table of the columns
  they use, which resolves without it.

The image is given as for Azure Functions, but must be in a registry, any OCI registry, which the container app pulls it
from: an image which is only in the local Docker engine won't do. From a public repository it is pulled without
credentials. For a private one, set the user name and password the container app pulls it with, which are given to the
container app for the registry of the image, the host of its reference, or `docker.io` for one without a host. The
password is kept as a secret of the container app:

```shell
pulumi config set registryUsername <user>
pulumi config set --secret registryPassword <password or token>
```

They are, for example, a GitHub user with a token that has `read:packages` for ghcr.io, a Docker Hub user with an access
token, or, for an Azure Container Registry, a
[token](https://learn.microsoft.com/azure/container-registry/container-registry-repository-scoped-permissions) or a
service principal with `AcrPull`. The deploying machine pulls an image given by a tag itself, with the credentials of
`docker login` for its registry, so log in there too. An image given by its digest is deployed as it is, without Docker. One given by
a tag is pulled for `linux/amd64` by the deploying machine, which pins it by the digest the registry has for it, so that
running `pulumi up` again deploys a new image pushed with the same tag, as a new revision.

What an application has to do stays the same, but its image doesn't have to run outside a container. The stack has the
outputs `url`, `resourceGroupName`, `containerAppName`, `keyVaultName` and `keyVaultUri`. The URL is that of the
container app, `https://<name>.<the default domain of its environment>/`, which `urlEnvironment` is set to as well,
without the slash at the end. It isn't secret, though the configuration of a container app with secrets is, where its
ingress's host name is: the deployment checks that host name against the URL apart from it, and fails if they differ.

**The region.** The container app and all of its resources above are in the region of the stack,
`azure-native:location`, unless `containerAppLocation` is set to another one, such as `uksouth`, for a region short of
capacity for new Container Apps environments (see [Regions](#regions)):

```shell
pulumi config set containerAppLocation uksouth
```

The rest of the stack, such as the function apps and Event Hubs of other applications, stays where it is. Their calls to
the URL of the container app, and the container app's to them, cross the regions, which adds about 20–30 ms between
`swedencentral` and `uksouth` or `francecentral`. Changing the region replaces the resources of the container app, its
environment included, and gives the container app another URL, as the default domain of its environment changes.

An application on Container Apps has no database, no Kafka triggers and no virtual network, and the deployment fails if
`database`, `kafkaTriggers`, `virtualNetwork` or `virtualNetworkId` is set. Its own Kafka clients reach Event Hubs as on
Azure Functions. The migrate admin process could run as a Container Apps job, and the environment be integrated with a
subnet of its own, which is left for later.

**The time of a request.** The ingress of Container Apps ends a request after 240 seconds, which can't be changed on the
Consumption profile: [premium ingress](https://learn.microsoft.com/azure/container-apps/premium-ingress), with an idle
timeout of up to 30 minutes, needs a dedicated workload profile, which is billed all the time. An application which
answers more slowly than Azure Functions allows, whose front end ends a request after 230 seconds, isn't helped by
Container Apps: it has to answer at once and let the caller ask for the result later.

**What it costs.** A replica is billed by the second for its vCPUs and memory as long as it runs, not only while it
serves requests, until the container app scales to zero after the cooldown, 300 seconds by default. A replica using
under 0.01 vCPU and receiving under 1,000 bytes a second is billed at a lower idle rate. Each subscription has a monthly
grant of 180,000 vCPU-seconds, 360,000 GiB-seconds and 2 million requests, about 50 hours of a replica with 1 vCPU and
2 GiB. So an application which does nothing between requests costs about as much as on Flex Consumption, or less, but
one which polls in the background, as the state machine does, may never count as idle. See
[billing](https://learn.microsoft.com/azure/container-apps/billing).

## Kafka on Event Hubs

An application using the Kafka transport of [transport-kafka](https://github.com/the-backend-project/transport-kafka)
runs against Kafka locally, and against [Azure Event Hubs](https://learn.microsoft.com/azure/event-hubs/azure-event-hubs-kafka-overview)
when deployed: Event Hubs speaks the Kafka protocol, and its event hubs are the topics. The deployment provisions it
as an option:

- **The namespace.** `eventHubs` names the event hubs of a namespace which the stack creates, in a resource group of its
  own, and exports as `eventHubsNamespace`, its resource id. The namespace is of the Standard tier, the lowest with the
  Kafka endpoint, with one throughput unit. Several applications share a namespace, e.g. one which produces records and
  one which consumes them: the stack of one creates it, and the stacks of the others set `eventHubsNamespace` to its
  resource id instead.
- **The connection.** Each application gets an authorization rule of its own on the namespace, which may send and
  listen, and connects with its connection string. The deployment sets the environment variables named in
  `kafkaBootstrapServersEnvironment` to the Kafka endpoint, `<namespace>.servicebus.windows.net:9093`, and
  `kafkaSaslJaasConfigEnvironment` to the `sasl.jaas.config` of the Kafka clients, which holds the connection string
  and is a secret. Which variables an application reads its Kafka settings from is its own, so they are named in the
  configuration. Set the constant ones, `security.protocol` `SASL_SSL` and `sasl.mechanism` `PLAIN`, in `environment`.
- **Consuming.** A function app scales to zero, and a consumer polling Kafka stops with it. There the Functions host
  consumes, with a Kafka trigger, and sends the records to the application as a `POST` to the trigger's function, which
  `KafkaTriggerFilter` of transport-kafka answers. `kafkaTriggers` lists the functions, each with the event hub it
  consumes and its consumer group, which defaults to the function's name. Their names are given to the filter, as in
  `KafkaTriggerFilter.of(stateMachine, inbox).function("orders")`.

The deployment generates what transport-kafka's
[README](https://github.com/the-backend-project/transport-kafka#records-delivered-by-the-azure-functions-host) asks
of the host. Each trigger is a function of its own in the package, with a `function.json` which consumes in batches
with `"dataType": "string"` and retries a failed invocation without end, with a backoff of up to a minute. `host.json`
gets the extension bundle 4.x, with the Kafka extension, and `commitOnFailure` turned off with `maxRetries` `-1`, so
that the host doesn't commit the offsets of an invocation which failed, which would lose its records.

For example, with an application which reads `KAFKA_*` variables as the properties of its Kafka clients, as the apps
of [ncpeh-demo](https://github.com/the-backend-project/ncpeh-demo) do, the stack of the producer creates the namespace:

```shell
pulumi config set --path 'eventHubs[0]' ncpeh.disclosures
pulumi config set kafkaBootstrapServersEnvironment KAFKA_BOOTSTRAP_SERVERS
pulumi config set kafkaSaslJaasConfigEnvironment KAFKA_SASL_JAAS_CONFIG
pulumi config set --path environment.KAFKA_SECURITY_PROTOCOL SASL_SSL
pulumi config set --path environment.KAFKA_SASL_MECHANISM PLAIN
pulumi up
```

and the stack of the consumer, here in the same project, connects to it with a trigger:

```shell
pulumi config set eventHubsNamespace "$(pulumi stack output eventHubsNamespace --stack <producer stack>)"
pulumi config set --path 'kafkaTriggers[0].function' disclosures
pulumi config set --path 'kafkaTriggers[0].topic' ncpeh.disclosures
pulumi config set --path 'kafkaTriggers[0].consumerGroup' ncpeh-portal
pulumi up
```

The stack which created the namespace must be destroyed last, as destroying it deletes the namespace and its records.

## Secrets

The values of `secretEnvironment`, and the connection strings of [Event Hubs](#kafka-on-event-hubs), are encrypted in
the stack configuration and state by Pulumi, and kept in a Key Vault of the application, the stack output
`keyVaultName`. Each is a secret of the vault, named after its variable with hyphens for underscores, as in
`SIGNING-KEYS` for `SIGNING_KEYS`, and the app setting of the variable is a reference to that version of it:

```
@Microsoft.KeyVault(SecretUri=https://<vault>.vault.azure.net/secrets/SIGNING-KEYS/<version>)
```

So the function app's configuration shows where the secrets are, not their values. The application's user-assigned
identity has the role Key Vault Secrets User on the vault, granted before the function app is created, and the
function app resolves the references with it, as its `keyVaultReferenceIdentity`. The vault authorizes with Azure
RBAC, and the deploying principal writes the secrets through Azure Resource Manager, which its rights on the resource
group allow, so it needs no role on the vault. A new value is a new version of the secret, and so a new reference,
which restarts the function app with it.

The migrate admin process is given no secrets, as before.

A [container app](#container-apps) refers to the same secrets with
[secrets of its own in Key Vault](https://learn.microsoft.com/azure/container-apps/manage-secrets#reference-secret-from-key-vault),
named after the variable in lower case with hyphens for underscores, as in `signing-keys`, which it reads with the
user-assigned identity, and its environment variables refer to them. A new value is a new version of the secret, and
so a new revision of the container app.

The [status of the references](https://learn.microsoft.com/azure/app-service/app-service-key-vault-references#troubleshoot-key-vault-references)
shows whether they resolved:

```shell
az webapp config appsettings list --resource-group "$(pulumi stack output resourceGroupName)" \
  --name "$(pulumi stack output functionAppName)" --query "[?name=='SIGNING_KEYS']"
```

## Deploying from GitHub Actions

A workflow can deploy a stack without passwords: it logs in to Azure with
[OpenID Connect](https://docs.github.com/actions/security-for-github-actions/security-hardening-your-deployments/configuring-openid-connect-in-azure)
as a service principal, keeps Pulumi's state in Azure Blob Storage, and encrypts the secrets of the stack
configuration with a key in Key Vault, so that the configuration, secrets included, can be committed. The reusable
workflow `deploy-azure.yml` of [the-backend-project/agents](https://github.com/the-backend-project/agents) does this.

`bin/bootstrap-github.sh` sets it up for a repository and a GitHub environment, once, logged in with `az login` as an
Owner of the subscription and with `gh` as an admin of the repository:

```shell
bin/bootstrap-github.sh the-backend-project/ncpeh-demo azure swedencentral
```

It registers the resource providers it needs, `Microsoft.Storage` and `Microsoft.KeyVault`, if the subscription hasn't
yet, and creates, in a resource group `deploy-<repository>-<environment>`:

- a storage account with a container `pulumi-state` for Pulumi's state, with shared keys turned off, which Pulumi
  reads with the login of the Azure CLI,
- a Key Vault with an RSA key `pulumi`, Pulumi's [secrets provider](https://www.pulumi.com/docs/iac/concepts/secrets/#available-encryption-providers),

and, in Microsoft Entra ID, an app registration with a service principal and a federated credential
`github-<environment>` for the environment of the repository. Its subject follows the repository's setting for the
subject claims of its OIDC tokens, which GitHub gives at `repos/<owner>/<repository>/actions/oidc/customization/sub`:
`repo:<owner>/<repository>:environment:<environment>`, or, with immutable subject claims, with the IDs of the owner and
the repository as well, as in `repo:the-backend-project@181449229/ncpeh-demo@1496889303:environment:azure`. The script
refuses a repository with a custom template for the claims. The service principal has
Contributor and Role Based Access Control Administrator on the subscription, as the deployment creates resource groups
and role assignments, Storage Blob Data Contributor on the state, and Key Vault Crypto User on the key. The one who runs
the script gets Storage Blob Data Contributor and Key Vault Crypto Officer, to use the same state and key from their
own machine.

Last, it creates the environment in the repository, where its protection rules, such as required reviewers, can be
set, and sets its variables:

| Variable | Value |
|---|---|
| `AZURE_CLIENT_ID`, `AZURE_TENANT_ID`, `AZURE_SUBSCRIPTION_ID` | The service principal, its tenant and the subscription, for `azure/login` |
| `PULUMI_BACKEND_URL` | `azblob://pulumi-state?storage_account=<account>` |
| `PULUMI_SECRETS_PROVIDER` | `azurekeyvault://<vault>.vault.azure.net/keys/pulumi` |

Running it again adds only what is missing, and replaces the subject of the federated credential if the repository's
setting has changed since. The service principal doesn't log in to the databases, whose administrator is a managed
identity of their own (see [The server administrator](#the-server-administrator)), so a stack may be deployed from the
workflow and from a machine alike.

A program that finds the images of a release with `Release` (see [Deploying a release](#deploying-a-release)) needs no
lookup of its images in the workflow, only the stack setting `registry`, such as `ghcr.io/<owner>` for the packages of
the repository's owner. A private package needs `docker login` to the registry first in the workflow.

To work with the same stacks from a machine, log in to the backend with the Azure CLI's login:

```shell
az login
pulumi login 'azblob://pulumi-state?storage_account=<account>'
pulumi stack init <stack> --secrets-provider 'azurekeyvault://<vault>.vault.azure.net/keys/pulumi'
```

## Using the component

A Pulumi program of your own can use the `FunctionsApp` component directly, for example to deploy several applications
in one stack or to add resources of its own. The library is published to the GitHub Packages of this repository, which
needs a token with `read:packages` also for a public package, in `~/.m2/settings.xml` as a server with the id of the
repository:

```xml
<repositories>
  <repository>
    <id>github-deploy-azure</id>
    <url>https://maven.pkg.github.com/the-backend-project/deploy-azure</url>
  </repository>
</repositories>

<dependency>
  <groupId>com.github.thxmasj.backend.deploy</groupId>
  <artifactId>deploy-azure</artifactId>
  <version>...</version>
</dependency>
```

The component takes a name, which its resources are named after, and `FunctionsAppArgs`, built with
`FunctionsAppArgs.functionsAppArgs(image)`. Every setting but the image has a default, the same as in
[Configuration](#configuration), and the settings are in groups, each a record with a builder of
its own, which a static method named after the group starts, e.g. `FunctionsAppArgs.Scale.scale()`:

| Group | Settings |
|---|---|
| `FunctionsAppArgs` | `image`, `workDirectory`, `virtualNetworkId` |
| `Environment` | `variables`, `secrets`, `urlVariables`: `environment`, `secretEnvironment` and `urlEnvironment` of the configuration, and `outputs` |
| `Database` | `schema`, `role`, `databaseId`, which its builder `database(schema, role, databaseId)` is given, and `migrateArgs`, `deployerIp`, `provisionImage` |
| `Scale` | `instanceMemory`, `maximumInstanceCount` |
| `Alerts` | `emails`, `frequency` |
| `Functions` | `definitions`, `hostExtensions` |

A group given to the builder replaces the group's defaults, so build it with its builder, which keeps the defaults of
what isn't set; the builder of `FunctionsAppArgs` takes the group's builder too. Use the builders rather than the
constructors of the records, which change when a setting is added. Their methods are meant to be imported statically:
[Main](src/main/java/com/github/thxmasj/backend/deploy/Main.java) is an example: the program of this repository, which
reads the settings from the stack configuration.

As with the stack configuration, the component gives an application no database unless the builder of
`FunctionsAppArgs` is given one (see [An application without a database](#an-application-without-a-database)). It
creates no database of its own either: the program creates it with the component `SqlDatabase`, or takes that of
another stack, and gives the application its resource id, `databaseId()`, along with its schema and role. Several
applications given the same id share it (see [Sharing a database](#sharing-a-database)). The settings of the database,
`collation`,
`minCapacity`, `maxCapacity`, `autoPauseDelay`, `useFreeLimit`, `freeLimitExhaustionBehavior` and `maxSize`, are in
`SqlDatabaseArgs`, built with `SqlDatabaseArgs.sqlDatabaseArgs()`, along with `virtualNetworkId`, the network the
server gets a private endpoint in. The component `VirtualNetwork` creates the network of
[The virtual network](#the-virtual-network), whose `virtualNetworkId()` both `FunctionsAppArgs` and `SqlDatabaseArgs`
take. The component's `databaseServer()` and
`databaseName()` are empty without a database. `keyVaultName()` and `keyVaultUri()` are the vault of the secrets, see
[Secrets](#secrets).

```java
import static com.github.thxmasj.backend.deploy.FunctionsAppArgs.Alerts.alerts;
import static com.github.thxmasj.backend.deploy.FunctionsAppArgs.Database.database;
import static com.github.thxmasj.backend.deploy.FunctionsAppArgs.functionsAppArgs;
import static com.github.thxmasj.backend.deploy.SqlDatabaseArgs.sqlDatabaseArgs;

var db = new SqlDatabase("hello-world-db", sqlDatabaseArgs().autoPauseDelay(-1).build(), ComponentResourceOptions.Empty);
var app = new FunctionsApp("hello-world", functionsAppArgs("hello-world-api")
    .database(database("hello_world", "HelloWorld", db.databaseId()))
    .alerts(alerts().emails(List.of("ops@example.com")))
    .build(), ComponentResourceOptions.Empty);
ctx.export("url", app.url());
```

The function app is named after the component, with a random suffix, as its name is the first label of its host name
and must be globally unique. To give the URL of an app to other apps, or to an app whose settings depend on it, make
the name first with `FunctionsAppName` and give it to the component in place of the name. Its `url()` is `https://` and
the host name, without a slash at the end, so that a path can be added. `outputs` of `Environment` are environment
variables whose values are outputs of other resources, such as these URLs; like `variables`, they are set for the
application and the migrate admin process, where `secrets` are set for the application only. Here an identity provider
knows the redirect URI of the client of another application, which knows the identity provider as its issuer
(`clients` stands for the program's own method building the identity provider's `CLIENTS`), and both share the database
of the example above:

```java
var idpName = new FunctionsAppName("identity-provider", ComponentResourceOptions.Empty);
var portalName = new FunctionsAppName("portal", ComponentResourceOptions.Empty);
var idp = new FunctionsApp(idpName, functionsAppArgs("identity-provider-api")
    .database(database("identity_provider", "IdentityProvider", db.databaseId()))
    .environment(environment().outputs(Map.of("CLIENTS", clients(portalName.url().applyValue(u -> u + "/callback")))))
    .build(), ComponentResourceOptions.Empty);
var portal = new FunctionsApp(portalName, functionsAppArgs("portal-api")
    .database(database("portal", "Portal", db.databaseId()))
    .environment(environment().outputs(Map.of("ISSUER", idpName.url())))
    .build(), ComponentResourceOptions.Empty);
```

`FunctionsApp` knows nothing of Event Hubs or Kafka. It takes other functions than the one proxying HTTP requests,
such as those with a trigger of a message broker, in `Functions`: `FunctionDefinition`s, each a name and its
`function.json`, and the settings of the extensions of the host they use. The app settings they refer to are set in the
`secrets` of `Environment`, along with the application's own.

Event Hubs is added by components of its own, which `Main` combines with `FunctionsApp`, or, without Kafka triggers,
with `ContainerApp`:

- `EventHubs` creates a namespace with event hubs. A program deploying several applications creates it once.
- `EventHubsAccess` gives an application access to the namespace, by its `namespaceId()`: an authorization rule of its
  own, with `bootstrapServers()` and `saslJaasConfig()` for the application's Kafka clients, and `triggerEnvironment()`
  for its Kafka triggers.
- `KafkaTrigger.definition()` is the function of a Kafka trigger, and `KafkaTrigger.HOST_EXTENSIONS` the settings of the
  host it needs.

```java
var access = new EventHubsAccess("portal", eventHubs.namespaceId(), ComponentResourceOptions.Empty);
var trigger = new KafkaTrigger("disclosures", "ncpeh.disclosures", "ncpeh-portal");
var args = functionsAppArgs("ncpeh-portal")
    .database(database("portal", "Portal", db.databaseId()))
    // and the application's own KAFKA_* variables in the secrets, if it has Kafka clients
    .environment(environment().secrets(access.triggerEnvironment()))
    .functions(functions().definitions(List.of(trigger.definition())).hostExtensions(KafkaTrigger.HOST_EXTENSIONS))
    .build();
```

The component `ContainerApp` deploys an application without a database to Container Apps (see
[Container Apps](#container-apps)). It takes a name, which must also be that of a container app, at most 32 characters,
and `ContainerAppArgs`, built with `ContainerAppArgs.containerAppArgs(image)`, whose groups `Environment` and `Alerts`
are those of `FunctionsAppArgs`, and whose `Scale` has `cpu` and `maximumReplicaCount`, the `cpu` and
`maximumInstanceCount` of the configuration. Its `location`, `containerAppLocation` in the configuration, is the region
of the container app and all of its resources, by default that of the stack. Its `registryCredentials`, a
`RegistryCredentials` of a user name and a secret password, `registryUsername` and `registryPassword` in the
configuration, are those the container app pulls the image from a private registry with. Its `url()` may be given to
other applications in their `outputs`:

```java
import static com.github.thxmasj.backend.deploy.ContainerAppArgs.Scale.scale;
import static com.github.thxmasj.backend.deploy.ContainerAppArgs.containerAppArgs;

var engine = new ContainerApp("engine", containerAppArgs("ghcr.io/example/engine@sha256:...")
    .scale(scale().cpu(2).maximumReplicaCount(3))
    .build(), ComponentResourceOptions.Empty);
var api = new FunctionsApp("api", functionsAppArgs("ghcr.io/example/api@sha256:...")
    .environment(environment().outputs(Map.of("ENGINE_URL", engine.url())))
    .build(), ComponentResourceOptions.Empty);
```

### Deploying a release

A program finds the images of a release of the application itself with `Release`, from the registry the release
published them to, rather than being given each image by its digest. Each image is named by a setting of the stack
configuration and by its package in the release:

```java
var images = Release.of(ctx)
    .image("apiImage", "kibitzer-api")
    .image("engineImage", "kibitzer-engine")
    .resolve();
var engine = new ContainerApp("engine", containerAppArgs(images.get("engineImage")).build(),
    ComponentResourceOptions.Empty);
var api = new FunctionsApp("api", functionsAppArgs(images.get("apiImage")).build(), ComponentResourceOptions.Empty);
```

The packages are in the OCI registry of the stack setting `registry`, which gives its host and the namespace of the
packages, if there is one, such as `ghcr.io/the-backend-project`, `docker.io/example`, `example.azurecr.io` or
`registry.example.com:5000/team`. It must begin with the host, which has a dot or a port, or is `localhost`, as Docker
reads it, without a scheme such as `https://`. It is taken in lower case, as repositories are named, so
`ghcr.io/${{ github.repository_owner }}` does for an owner with capitals. The release is the tag of the stack setting
`release`, or, when it is empty, the highest version tag, `MAJOR.MINOR.PATCH`, that every package the program asks for
has. Other tags, such as `main`, are ignored, and a release whose images haven't all been published, as when one of its
jobs failed, is skipped rather than half-deployed. `resolve()` lists the tags with the registry API, which most registries, ghcr.io and
Docker Hub among them, answer only with a token, even for a public package: it takes the credentials `docker login`
stored for the registry, in `~/.docker/config.json` or a credential helper, if there are any, and otherwise an
anonymous token, which reads public packages only. A registry which asks for a user name and password instead gets
those of `docker login`, and the identity token `az acr login` stores for an Azure Container Registry is exchanged for
a token as Docker does. A program run by `pulumi up` on a machine finds the same images as in a workflow.

An image whose setting is set in the stack configuration is taken as it is, such as an image that isn't of the release,
or one built locally, and isn't looked up. Every other image is `<registry>/<package>:<release>`, pinned by its
digest as a `ContainerApp` pins an image given by a tag, so that a function app and a container app deploy the same
image, and a new image pushed with the same tag is deployed when `pulumi up` runs again. `resolve()` exports the release
as the output `release`, if an image is of it, and each image as an output named after its setting, which a workflow
can report from the stack outputs. In the [deployment diagram](#the-deployment-diagram) it looks nothing up: the image
of a package is `<registry>/<package>:<release>`, with `release` for a release that isn't set. A test of the
program under Pulumi's mocks sets the image settings in its configuration, so that nothing is looked up or pulled.

A program that reads its images from the stack configuration today moves to `Release` by adding each image with its
setting and package, and removing the image settings from the stack configuration, or keeping one to deploy an image
other than the release's. The program of this repository does the same for the setting `imagePackage`.

`ProvisionDatabase` runs in Azure, from the image `provisionImage` of `Database`, which is by default the one published
with the version of deploy-azure the program depends on (see [Provisioning in Azure](#provisioning-in-azure)). The
deploying machine pulls it with Docker.

## The deployment diagram

`DeploymentDiagram` draws a UML deployment diagram of what a stack's components create, from the program itself, so
that it can't drift from what is deployed. It runs the program with the configuration of the stack under Pulumi's mocks,
which create nothing: drawing needs neither Azure nor Docker, and `FunctionsApp` neither inspects nor exports its image
then, nor does `ContainerApp` pin its image, nor `Release` look up the images of a release. It shows:

- what the components create: the function app or the container app of each application and its Key Vault, and the function apps of its
  provisioning and of its migrate admin process for an application with a database, the SQL server with its database, and the Event Hubs
  namespace with its event hubs. A database, network or namespace of another stack, given by its resource id, is shown
  too, and says so. Each is labelled with the name of its resource, as a Key Vault is with the one in the stack output
  `keyVaultName`.
- each virtual network as a boundary around its subnets, and each subnet around what is deployed into it: the function
  apps integrated with the network in the subnet of function apps, and the private endpoints of SQL servers in the
  subnet of private endpoints. What isn't in the network, such as a Key Vault, an SQL server or an application not
  integrated with it, is drawn outside it. As a function app in a network is in the resource group of its application,
  not in that of the network, the resource groups aren't drawn as boxes: the legend says which resources share one.
- on each function app, its deployment package, named after the image it is built from, and marked `migrate` for the
  migrate admin process. That of provisioning is named after its image, `deploy-azure-provision`. On each container
  app, the image it runs.
- the communication paths: HTTPS from an application to each one whose URL is in its environment (`outputs` or
  `variables`, not `secrets`), TDS from each application with a database, from its provisioning and from its migrate
  admin process, to the SQL server, or to its private endpoint, for an application in its network, and from there on to the server, and Kafka to
  the namespace from each application with an `EventHubsAccess` of its name.
- a note on the SQL server with its firewall rule for Azure services, or its private endpoint and disabled public
  endpoint, and its authentication, and a legend saying which
  paths reach public endpoints, and that a function app in a subnet sends its outbound traffic through it.

The icons are Microsoft's [Azure architecture icons](https://learn.microsoft.com/azure/architecture/icons/), V25, which
their terms allow in architecture diagrams and documentation, unchanged. The SVG embeds them, and its lines and text
follow the colour scheme of the page, light or dark, as the diagrams of the backend project's `diagram` library do.

The program of this repository draws its stack's diagram in a mode of its own, in the directory of `Pulumi.yaml`. It
reads the stack configuration with `pulumi config --show-secrets`, of the stack selected unless one is given, so it
needs the stack's secrets provider, such as `PULUMI_CONFIG_PASSPHRASE`:

```sh
mvn package -DskipTests
java -jar target/deploy-azure.jar diagram docs/deployment.svg [<stack>]
```

A program of your own draws its diagram the same way, from a mode of its own beside the one Pulumi runs. Nodes that
aren't resources of the program, such as the callers from outside Azure and the deploying machine, are the
application's to add, in PlantUML given to `outside`. Their paths reach the nodes of the diagram by their aliases: a
function app's or a container app's is its name with `_` for `-`, as in `identity_provider`, its Key Vault's that with `_vault` added, the
function apps of its provisioning and its migrate admin process's that with `_provision` and `_migrate` added, and an
SQL server's, a network's or a
namespace's the name of its component the same way, such as `hello_world_db`. A private endpoint's is that of its
server with `_endpoint` added, and a subnet's that of its network with `_functions` or `_private_endpoints` added. The
diagram is drawn from the top down, so a node with a path into Azure comes above it.

```java
public static void main(String[] args) {
  if (args.length == 2 && args[0].equals("diagram"))
    DeploymentDiagram.of(Deploy::stack)
        .outside("""
            node "Browser" <<device>> as browser
            browser --> portal
            """)
        .draw(Path.of(args[1]));
  else
    Pulumi.run(Deploy::stack);
}
```

`plantUml()` gives the PlantUML instead of the SVG, which expects the icons in `azure/` beside it, and
`configuration(project, stack, settings)` runs the program with settings of its own rather than a stack's, as in a test.

## Microsoft Entra authentication

Nothing logs in to the database with a password. The server allows Microsoft Entra authentication only, and every
login presents an Entra access token for Azure SQL, whose resource is `https://database.windows.net/`.

### The server administrator

The administrator of the server is a user-assigned managed identity which `SqlDatabase` creates with the server,
`sql-administrator` in the resource group of the database. Each stack with an application using the database assigns it
to the function app provisioning the database, which it finds from `databaseId`, also when another stack created the
database. Assigning an identity is an action on it in Azure RBAC, which Contributor allows, so it needs no
permissions in Microsoft Entra ID, which creating a group as the administrator would.

No principal outside Azure logs in to the database, the one deploying neither: the deploying machine calls the
function app provisioning the database instead. Azure gives tokens of a managed identity only to the resources it is
assigned to, so to inspect the database, make yourself the administrator for a while (see
[Limitations](#limitations)).

### Who runs what

| Step | Runs | Where | Logs in to the database as | May |
|---|---|---|---|---|
| Provisioning | `ProvisionDatabase` of deploy-azure, from its own image | The function app provisioning the database | The server administrator, a managed identity | Anything |
| Migration | The application's image, with `migrateArgs` | The function app of the migrate admin process | The user `<name>-migrate`, a managed identity | Create schemas and tables, and grant access to what it owns |
| The application | The application's image | The function app | The user `<name>`, a managed identity | What the migrate admin process granted its role |

Provisioning and the migrate admin process run in Azure because the deploying machine can't get tokens for a managed
identity: Azure gives them to the resources the identity is assigned to only. Provisioning also needs to be in the
virtual network, if there is one, as the server is reached there only. The migrate admin process's user in the database has `CREATE SCHEMA` and
`CREATE TABLE` and nothing else, as the `migrate` services of the apps have for local runs. It owns the schemas it
creates, which lets it create tables in them and grant the application's role access to them.

### The migrate admin process in Azure

The migrate admin process runs in a function app of its own, `<name>-migrate` with a random suffix, on a Flex
Consumption plan of its own, which costs nothing while it doesn't run: a migration is well within the monthly free
grant of Flex Consumption. Its package holds the file system of the image, as the application's does, and a function
on the Python runtime, which runs the entry point with `migrateArgs` and answers with what it wrote and its exit
status. A custom handler, as the application runs as, must serve HTTP, which the migrate admin process doesn't.

- **Its identity.** The function app has the managed identity of the migrate admin process, and not that of the
  application, so the application never gets its tokens, nor the migrate admin process the application's. Its storage
  account is its own too.
- **Its environment.** Its app settings are the environment of the migrate admin process, as in
  [The environment](#the-environment), without the secrets.
- **Running it.** After provisioning the database and deploying the package, the deploying machine gets a function key
  of the function app with the Azure CLI, and calls the function with `curl`, at `https://<host>/api/migrate`. It waits
  for the host to start and find the function, but doesn't call again once the function answered, prints what the
  migrate admin process wrote, and fails unless it exited with 0. Only the deploying machine's IP address, `deployerIp`,
  is let through to the function app.
- **Its lines.** The function writes the lines of the migrate admin process to the log of the function app, which goes
  to the Application Insights of the application.
- **Its time.** Azure's front end waits at most 230 seconds for an HTTP response, so the function stops a migrate admin
  process still running after 200 seconds, and answers with the status 124. See [Limitations](#limitations).

### Provisioning in Azure

Provisioning runs in a function app of its own, `<name>-provision` with a random suffix, on a Flex Consumption plan of
its own, integrated with the subnet of function apps if the application is in a virtual network, as the migrate admin
process's is. Its package is built from an image of deploy-azure, not from the application's: `ProvisionDatabase` as a
native executable, built with GraalVM as the apps of the backend project are, which serves HTTP as a custom handler, as
the application does.

- **Its image.** `provision/Dockerfile` builds it, and each release publishes it as
  `ghcr.io/the-backend-project/deploy-azure-provision:<version>`, and the library with it pinned by its digest as the
  default of `provisionImage`. The program of this repository, built from `main`, takes the one the workflow Build last
  published from `main`, `ghcr.io/the-backend-project/deploy-azure-provision:main`. `provisionImage` takes another one,
  such as one built locally while changing `ProvisionDatabase` (see [Building and testing](#building-and-testing)).
- **Its identity.** The function app has the managed identity that is the server's administrator, besides the
  system-assigned one which accesses its storage account. It gets a token of the administrator from the identity
  endpoint of Azure Functions when it is called, and nothing else in the stack has the identity.
- **Its environment.** Its app settings are what it provisions: the host and name of the database, the names and client
  ids of the users of the application and the migrate admin process, the role, the schema, and the client id of the
  administrator.
- **Running it.** After deploying the package, the deploying machine calls the function, at `https://<host>/provision`,
  as it calls that of the migrate admin process: with a function key, which every request to the function app needs,
  and from `deployerIp`, the only address let through. The function answers with what it provisioned, and with its
  exit status in a header. It runs again when the package or its environment changes.

The function app holds the rights of the administrator for as long as it exists. It scales to zero between
deployments, and only the deploying machine, with a function key, reaches it.

`<name>` is the application's `name`, as the database may be shared with other applications. Provisioning changes the
application's own users, role and schema only, `databaseSchema`.

Stacks deployed before the migrate admin process had an identity of its own migrated as the administrator, so `dbo`
owns their schemas. Provisioning transfers the application's schema to the user `<name>-migrate`, if `dbo` owns it,
which then verifies and grants it as it does those it created. The permissions granted on the tables are kept. Stacks
deployed before the users were named after the application have the users `app` and `migrate`, which provisioning
renames.

### The database users of the managed identities

The application logs in as a user-assigned managed identity, which the deployment creates along with the function app,
and the migrate admin process as another. Their database users are created by the provisioning step with

```sql
CREATE USER [<name>] WITH SID = <the client id of the identity>, TYPE = E
```

rather than `CREATE USER ... FROM EXTERNAL PROVIDER`. That would have the server look the identity up in Microsoft
Graph, which requires giving the server's own identity permissions in Entra ID, such as the Directory Readers role.
With the client id as the SID, nothing is looked up. This is why the identity is user-assigned: the client id of the
function app's system-assigned identity is not known to the deployment. If an identity is replaced, and with it its
client id, the provisioning step creates the user again, and hands the schemas the user `<name>-migrate` owned on to
the new one.

### Tokens in the application

The application gets the tokens of its managed identity itself, in `ManagedIdentityTokens` of `database-mssql` of the
backend libraries. When
`DATABASE_AUTHENTICATION` is `ActiveDirectoryManagedIdentity`, the data source gets an access token callback of the
SQL Server driver, which the driver asks for a token whenever it opens a connection. The callback fetches the tokens

- from the endpoint Azure Functions, App Service and Container Apps give the application in `IDENTITY_ENDPOINT`, with
  the secret in `IDENTITY_HEADER`, or else
- from the Instance Metadata Service at `169.254.169.254`, which virtual machines and some container services have.

`DATABASE_USER` selects the user-assigned identity by its client id, or is unset for the system-assigned one. A token is
reused until five minutes before it expires, so most connections get one without a request.

### Why not the Azure SDK

The SQL Server driver can fetch the tokens itself, with `azure-identity` of the Azure SDK, which is the usual way. The
apps don't use it, as they are native images:

- `azure-identity` brings in MSAL, `azure-core`, Jackson 2 and more, where all that is needed is one HTTP request.
- It builds into a native image only when `org.slf4j` and `com.fasterxml.jackson` are also initialized at build time,
  as `azure-core` initializes classes at build time which log and parse JSON. Whether it then fetches tokens in a
  native image has not been tried. Every update of the Azure SDK would have to be tried in a native image again.
- The token source is independent of the driver's Entra support, so other token sources can be added beside it.

`ActiveDirectoryServicePrincipal` is the one mode which still uses `azure-identity`, on the JVM only, with the Maven
profile `entra-id` of the [identity provider](https://github.com/the-backend-project/identity-provider). deploy-azure itself uses Pulumi's Azure Native provider and the Azure CLI,
not the Azure SDK, and runs on the JVM on the deploying machine only.

### Other cloud providers

Managed identities are Azure's. AWS and GCP have identities of their own, and managed PostgreSQL which their
identities log in to: Amazon RDS and Aurora, and Google Cloud SQL. Their tokens, too, are short-lived and sent as the
password, so they fit the same approach: a small token source for each cloud, fetching tokens from the cloud's own
credentials endpoint without its SDK, supplying the password for each new connection. That is
[#186](https://github.com/the-backend-project/backend/issues/186). Azure Database for PostgreSQL takes Entra tokens, and
could use `ManagedIdentityTokens` for another resource. deploy-azure only deploys to Azure Functions.

## Configuration

| Key | Default | Description |
|---|---|---|
| `image` | | Container image of the application, for `linux/amd64`: a local one, or one in a registry, such as `ghcr.io/the-backend-project/hello-world-api@sha256:<digest>`, which is pulled for `linux/amd64` if it isn't in the local Docker engine. Log in to a private registry with `docker login` first. On Container Apps, one in a registry, by digest or by a tag, which is pinned by its digest, and which the container app pulls with `registryUsername` and `registryPassword` if they are set. Required unless `imagePackage` is set, and used instead of it when both are. |
| `imagePackage` | | Package of the application's image in a release published to `registry`, such as `identity-provider-api`, deployed when `image` isn't set: the image of the release `release`, pinned by its digest. See [Deploying a release](#deploying-a-release). |
| `release` | The latest | Tag of the release whose `imagePackage` is deployed. By default the highest version tag, `MAJOR.MINOR.PATCH`, of the package. |
| `registry` | | OCI registry of the packages of the release, with its host and the namespace of the packages, if any, such as `ghcr.io/the-backend-project`, `docker.io/example` or `example.azurecr.io`. Required with `imagePackage`. |
| `registryUsername` | | User name the container app pulls the image from its registry with, along with `registryPassword`. Only for `containerApps`: a function app is built from the image on the deploying machine, which pulls it with the credentials of `docker login`. See [Container Apps](#container-apps). |
| `registryPassword` | | Password or token of `registryUsername`, set with `--secret`, kept as a secret of the container app |
| `hosting` | `functions` | Where the application runs: `functions`, Azure Functions on Flex Consumption, or `containerApps`, Azure Container Apps on the Consumption workload profile, without a database, Kafka triggers or virtual network. See [Container Apps](#container-apps). |
| `name` | Stack name | Name of the application, used to name its resources. Lower case letters, digits and hyphens. |
| `database` | `false` | Whether the application has a database, which the stack creates unless `databaseId` is set. See [The database](#the-database). With `false`, the settings of the database, from `migrateArgs` to `databaseId`, `deployerIp` and `provisionImage` are ignored. See [An application without a database](#an-application-without-a-database). |
| `migrateArgs` | `["migrate"]` | Arguments to the image's entry point which run the migrate admin process |
| `environment` | `{}` | Additional environment variables for the application and the migrate admin process |
| `secretEnvironment` | `{}` | Additional environment variables for the application only, set with `--secret`. They are encrypted in the stack configuration and state, and kept in a Key Vault, which the app settings refer to. See [Secrets](#secrets). |
| `urlEnvironment` | `[]` | Environment variables for the application and the migrate admin process set to the URL of the application, `https://` and its host name without a trailing slash |
| `databaseRole` | | Role given access to the schema by the migrate admin process, and to the application's user, required for an application with a database. Not used by another application sharing the database. |
| `databaseSchema` | | Schema holding the state machine's tables, required for an application with a database. Not used by another application sharing the database. |
| `databaseCollation` | `Norwegian_100_CS_AS_SC_UTF8` | Collation of the database. This and the settings of the database below, to `databaseMaxSize`, apply when the stack creates the database. |
| `databaseMinCapacity` | `0.5` | Minimum number of vCores of the database while it is not paused |
| `databaseMaxCapacity` | `1` | Maximum number of vCores of the database |
| `databaseAutoPauseDelay` | `0` | Minutes without connections before the database pauses, at least 15, `-1` to never pause, or `0` for Azure's default, 60 minutes. A free database takes Azure's delay only, so it can't be set with `databaseUseFreeLimit`. |
| `databaseUseFreeLimit` | `false` | Whether to use the [free Azure SQL Database offer](https://learn.microsoft.com/azure/azure-sql/database/free-offer), of which a subscription has up to ten databases. Only a new database can be made free. See [Limitations](#limitations) for what a free database can't do. |
| `databaseFreeLimitExhaustionBehavior` | `AutoPause` | What happens when a free database has used up its monthly allowance: `AutoPause`, which pauses it until the allowance is renewed at the start of the next month, or `BillOverUsage`, which keeps it running and bills what it uses beyond the allowance at the serverless price. A database switched to `BillOverUsage` can't be switched back. Only with `databaseUseFreeLimit`. |
| `databaseMaxSize` | `0` | Maximum size of the database in GB, which its storage is billed by, or `0` for Azure's default, 32 GB |
| `databaseId` | Created | Resource id of the database of another stack, its output `databaseId`, which the application shares. See [Sharing a database](#sharing-a-database). |
| `instanceMemory` | `512` | Memory in MB of each instance of the function app: 512, 2048 or 4096. Not used on Container Apps. |
| `cpu` | `0.5` | vCPUs of each replica of the container app, from 0.25 to 4 in steps of 0.25, each with 2 GiB of memory. Used on Container Apps only. |
| `containerAppLocation` | `azure-native:location` | Region of the container app and all of its resources, such as `uksouth`, where Azure is short of capacity for new Container Apps environments in the region of the stack. Used on Container Apps only. See [Container Apps](#container-apps). |
| `maximumInstanceCount` | `10` | Maximum number of instances the function app, or replicas the container app, scales out to |
| `alertEmails` | `[]` | Email addresses notified of the [alerts](https://the-backend-project.github.io/backend/monitoring/#alerts) on events of severity warning, error and critical. With none, the alerts are seen in Azure Monitor only. |
| `alertFrequency` | `15` | Minutes between the evaluations of the alerts, e.g. 1, 5, 10 or 15, or `0` for no alerts. The frequent ones [cost](https://the-backend-project.github.io/backend/monitoring/#costs) more. |
| `eventHubs` | `[]` | Event hubs, the Kafka topics, of an Event Hubs namespace which the stack creates and the application connects to. See [Kafka on Event Hubs](#kafka-on-event-hubs). |
| `eventHubsNamespace` | | Resource id of the Event Hubs namespace of another stack, its output `eventHubsNamespace`, which the application connects to |
| `eventHubsPartitionCount` | `1` | Partitions of each of the event hubs, 1 to 32, which the Standard tier can't change once an event hub is created |
| `kafkaBootstrapServersEnvironment` | | Environment variable set to the Kafka endpoint of the namespace, the `bootstrap.servers` of the application's Kafka clients |
| `kafkaSaslJaasConfigEnvironment` | | Environment variable set to the `sasl.jaas.config` of the application's Kafka clients, with the connection string. It is an app setting, and secret in the stack state. |
| `kafkaTriggers` | `[]` | Functions whose Kafka triggers deliver the records of an event hub to the application, each with `function`, `topic` and `consumerGroup`, which defaults to the function's name |
| `virtualNetwork` | `false` | Whether the stack creates a virtual network, which the function apps are integrated with, and the database the stack creates gets a private endpoint in. See [The virtual network](#the-virtual-network). |
| `virtualNetworkId` | | Resource id of the virtual network of another stack, its output `virtualNetworkId`, which the function apps are integrated with |
| `deployerIp` | Looked up | Public IP address of the deploying machine, the only one let through to the function apps provisioning the database and running the migrate admin process |
| `provisionImage` | The one published with this version | The image provisioning the database, built by `provision/Dockerfile`. See [Provisioning in Azure](#provisioning-in-azure). |

Structured values are set with `--path`, for example `pulumi config set --path 'environment.DATABASE_POOL_SIZE' 5`
and `pulumi config set --path 'alertEmails[0]' operations@example.com`.

## Troubleshooting

What the application writes to stdout, and what the Functions host logs, ends up in Application Insights within a few
minutes. Query it with the Azure CLI, which installs its `application-insights` extension when first used:

```shell
az monitor app-insights query \
  --app "$(az monitor app-insights component show --resource-group "$(pulumi stack output resourceGroupName)" --query "[0].appId" --output tsv)" \
  --analytics-query "union traces, exceptions, requests | where timestamp > ago(30m) | project timestamp, itemType, message, outerMessage, resultCode | order by timestamp asc" \
  --output table
```

- The application's own startup lines, such as `Listening on port`, show that the host started it. The host logs its
  custom handler settings as `HttpWorkerOptions`, where `EnableProxyingHttpRequest` must be `true`.
- `Exception while executing function: Functions.http-handler1` comes with the inner exception in the `details` of
  the exception, e.g. the status the application answered the host with.
- Failed logins to the database appear in the application's lines as exceptions of the SQL Server driver.
- What the migrate admin process wrote is printed by `pulumi up` when it has exited, and is among the traces in
  Application Insights, from the function app of the migrate admin process, whose name `az functionapp list
  --resource-group "$(pulumi stack output resourceGroupName)" --output table` lists, ending in `-migrate` and a random
  suffix. So is what provisioning did, from the function app ending in `-provision`.
- On Container Apps, what the application writes to stdout is in the console logs of the workspace in its resource
  group, and Container Apps' own events, such as a failure to pull the image, in its system logs:

  ```shell
  az monitor log-analytics query \
    --workspace "$(az monitor log-analytics workspace list --resource-group "$(pulumi stack output resourceGroupName)" --query "[0].customerId" --output tsv)" \
    --analytics-query "union ContainerAppConsoleLogs_CL, ContainerAppSystemLogs_CL | where TimeGenerated > ago(30m) | project TimeGenerated, Log_s | order by TimeGenerated asc" \
    --output table
  ```

- The events of the application are among its lines, as JSON (see [The lines for monitoring](#the-lines-for-monitoring)).
  For the apps of the backend project, see [finding the events](https://the-backend-project.github.io/backend/monitoring/#finding-the-events).
  Every line is collected, as the deployment excludes traces from the sampling of the Functions host.

## Limitations

- **Background work stops when the app scales to zero.** The state machine processes delayed triggers and forwards
  outgoing requests in the background, which only happens while an instance of the function app is running. With no
  incoming requests, timeouts and retries are delayed until the next request starts an instance. Configure
  [always ready instances](https://learn.microsoft.com/azure/azure-functions/flex-consumption-how-to#set-always-ready-instance-counts)
  if this matters.
- **Resuming a paused database is slow.** The first connection to a paused database waits until it has resumed, which
  can take a minute, while the Functions host expects the application to start within 30 to 60 seconds. The first
  requests after a pause may therefore fail. Set `databaseAutoPauseDelay` to `-1` to keep the database running, which
  a free database can't.
- **A free database has limits of its own.** The
  [free offer](https://learn.microsoft.com/azure/azure-sql/database/free-offer) gives each month 100,000 vCore seconds,
  32 GB of data and 32 GB of backups, so `databaseMaxSize` should be at most 32, and with `AutoPause` the database has
  at most 4 vCores. Azure fixes its auto-pause delay. It has no SLA, seven days of point-in-time restore and locally
  redundant backups. All the free databases of a subscription, up to ten, are in the region of the first one. With
  `AutoPause` the database can't be used for the rest of the month once the allowance is used up; with
  `BillOverUsage` it is billed instead, and can't go back to `AutoPause`. Only a new database can be made free: Azure
  doesn't convert an existing database, so changing `databaseUseFreeLimit` of a deployed database is expected to fail
  rather than replace it, and destroying and recreating the database loses its data.
- **No one logs in to the database from outside Azure.** The server's Entra administrator is its managed identity, and
  in a virtual network the server has no public endpoint, so the database can't be inspected from a machine as it
  is. An Owner of the subscription can make themselves the administrator for a while, with
  `az sql server ad-admin create`, and, in a network, enable public access with a firewall rule for their address, but
  the next `pulumi up` sets the identity and the settings back. An opt-in to keep a deploying machine's access is not
  configurable.
- **The function app provisioning the database holds the rights of the administrator.** It exists as long as the
  stack, scaled to zero between deployments, and only `deployerIp` with a function key reaches it. Its keys are not
  rotated, and it isn't stopped between deployments.
- **A shared database is shared in everything.** The applications sharing a database share its vCores, up to
  `databaseMaxCapacity`, and its size: one application's load slows the others, and when the database pauses, resumes
  or fails, it does so for all of them. Its users and roles are separate, but its administrator, network access and backups
  are the same. Applications which must not affect each other need a database each.
- **A secret removed is kept for 7 days.** Removing a variable from `secretEnvironment` deletes its secret, which Key
  Vault keeps as deleted for 7 days. Adding it again within that time fails, as the name is taken, unless the deleted
  secret is purged first with `az keyvault secret purge`.
- **The URL is that of the function app.** The function app is named by the deployment, with a random suffix, so that
  its URL is known when its settings are. Custom domains are not set up, and `urlEnvironment` does not follow them.
- **The database is public, unless in a virtual network.** Without [the virtual network](#the-virtual-network), it is
  reachable from all of Azure, protected by its firewall rule for Azure services and Entra authentication. In one, its
  public endpoint is disabled, and it is reachable from the network only. The Key Vaults, storage accounts and Event
  Hubs namespaces are public either way.
- **The virtual network hasn't been deployed yet.** The network, the integration of the function apps and the private
  endpoint are created as Azure's documentation describes them, and drawn by the tests, but not yet deployed. Check
  after deploying an application with a database in a network that it, its provisioning and its migrate admin process
  reach the database, with its public endpoint disabled, and that its Key Vault references resolve and its function app reaches its storage account, now that its
  traffic goes through the network.
- **The deploying machine needs access.** It calls the functions provisioning the database and running the migrate admin
  process over HTTPS, and needs to pull the image provisioning the database from ghcr.io.
- **Provisioning in a function app hasn't run in Azure yet.** It replaced provisioning from the deploying machine as the
  principal deploying. The image, the package and the call are checked by the tests and locally, but not yet deployed:
  check after deploying an application with a database that provisioning ran as the server's managed identity, also
  from a second stack sharing the database.
- **A migration must finish within 200 seconds.** The function of the migrate admin process answers within an HTTP
  request, which Azure's front end ends after 230 seconds, so it stops a migrate admin process still running after 200
  seconds, and the deployment fails. A longer migration would need the function to start it, and the deploying machine
  to ask for its result.
- **The migrate admin process in a function app hasn't run in Azure yet.** It replaced Azure Container Instances,
  which needed a container registry, and, in a virtual network, a NAT gateway. The package, the function and the call
  are checked by the tests and locally, but not yet deployed: check after deploying an application with a database
  that the migration ran, and what it wrote.
- **Container Apps hasn't been deployed yet.** The environment, the container app, its secrets and its alerts are
  created as Azure's documentation describes them, and checked by the tests under Pulumi's mocks, but not yet deployed.
  Check after deploying an application to Container Apps that it answers at its URL, that its secrets resolve, that it
  gets tokens of its identity, and that its lines for monitoring reach `ContainerAppConsoleLogs_CL` and raise alerts.
  A first deployment into a new workspace failed because the rules' query named that table before it existed; the
  query now resolves without it, which is still to be seen in Azure, as is that the rules fire once it has rows.
- **Container Apps takes no database, Kafka triggers or virtual network, and pulls public images only.** See
  [Container Apps](#container-apps).
- **A request to a container app ends after 240 seconds**, as one to a function app does after 230 seconds. See
  [Container Apps](#container-apps).
- **Event Hubs costs.** Unlike the rest of the deployment, an Event Hubs namespace of the Standard tier doesn't scale to
  zero: it has a fixed hourly price for its throughput unit, see
  [the pricing of Event Hubs](https://azure.microsoft.com/pricing/details/event-hubs/). The Basic tier, which is
  cheaper, has no Kafka endpoint.
- **Event Hubs is accessed with a connection string.** Applications and the Kafka triggers authenticate with the key of
  an authorization rule, which is kept in the Key Vault, rather than with the managed identity as the database does. The Kafka
  trigger of the Functions host takes OAuth tokens only from an OIDC token endpoint with a client id and secret, not
  from a managed identity, and Kafka's own clients would need a login callback handler for managed identity tokens,
  which the apps don't have yet
  ([transport-kafka#7](https://github.com/the-backend-project/transport-kafka/issues/7)). The SASL settings aren't tested in a native image by transport-kafka, and may need more
  reachability metadata.
- **The Kafka triggers haven't run in Azure yet.** The functions and settings are generated as transport-kafka and the
  Kafka extension describe them, and checked by the tests, but not yet deployed with an application which uses them.
  Check after deploying one that the host still proxies the application's HTTP requests, now that the package has
  functions of its own, and that the records reach it.
- **Stacks deployed with SQL authentication may lose their database.** Earlier versions of the deployment created the
  server with a SQL administrator and password. Deploying such a stack again switches the server to Entra
  authentication only, which may make Pulumi replace the server, and with it the database. This has not been tried.
  Run `pulumi preview` first, and look for replacements of the server and the database.
- **Stacks deployed with 0.8 lose their database.** Since 0.9.0 the server's administrator is its own managed identity,
  not the principal deploying, and the provider replaces a server whose administrator changes, so the first deployment
  with 0.9 makes a new server, with a new, empty database, and deletes the old one. 0.9.0 couldn't move the private
  endpoint to the new server, and stopped with the old server pending deletion: deploy with 0.9.1 or later. Back up
  the data first, if it is to be kept.

## Building and testing

```shell
mvn verify
```

builds the program and runs the tests. They check the deployment against
[What an application has to do](#what-an-application-has-to-do), and nothing else:

- `EventAlertLinesTest` checks that the query of the alerts selects and reads the example lines in
  [`event-lines.jsonl`](src/test/resources/event-lines.jsonl), which are written to the format of
  [The lines for monitoring](#the-lines-for-monitoring).
- `DeploymentDiagramTest` draws the deployment diagram of a program with several applications, and of the program of
  this repository, under Pulumi's mocks, and checks its nodes and paths.
- `ContainerAppTest` creates a container app under Pulumi's mocks, and checks its environment, ingress, scaling,
  environment variables, secrets and alerts. There is no local counterpart of `TestApplicationTest` for Container Apps,
  which runs the image as it is, with nothing built from it.
- `TestApplicationTest` deploys the test application in [`src/test/app`](src/test/app) locally, the way the deployment
  to Azure does: it builds the function package from the image and runs it with its launcher on the port the Functions
  host would give it. It checks that the application answers, and writes a line for monitoring. The test application is
  a native image linked with glibc, built with GraalVM from Java with the JDK's HTTP server.

  The test is skipped unless run by `bin/test-application.sh`, which builds the test application's image and runs
  `mvn verify` with it. With `TEST_IMAGE` set to the image of another application, the script tests that instead, and
  the test pulls it as a deployment does: it gets no database, so it must serve without one, and its endpoint `/` is
  expected to answer 200, with no check of what it answers or writes. The package runs on the machine itself, which
  must be `linux/amd64`, as Azure Functions is, and as the runners of CI are.
- `ProvisionDatabaseTest` calls the function of `ProvisionDatabase` on the JVM, and `ProvisionImageTest` calls it in
  the native executable of [`provision/Dockerfile`](provision/Dockerfile), run from its package as the Functions host
  does. Both give it an identity endpoint of their own and a database host that refuses connections, and check that it
  asks for a token of the administrator and answers with the driver's error and the exit status 1.
  `bin/test-application.sh` builds the image as `deploy-azure-provision` and runs `ProvisionImageTest` with it, which is
  skipped otherwise.

The tests have no database and don't deploy to Azure, so they don't run a migrate admin process: a local database would
be logged in to with passwords, where Azure uses managed identities, and provisioned unlike
[`ProvisionDatabase`](src/main/java/com/github/thxmasj/backend/deploy/ProvisionDatabase.java) does it. After a change
to what is deployed, or to the database or the migrate admin process, deploy the hello world demo and the identity
provider of the backend project as described above, and check that they answer.

A deployment from this repository takes the image provisioning the database last published from `main`, unless
`provisionImage` names another one. After a change to `ProvisionDatabase` or `provision/Dockerfile`, build the image
and deploy with it, before the change is on `main`. The image is built with the `mssql-jdbc` that Maven copies from its
repository into `target/provision`, verified against its checksum, rather than one downloaded in `docker build`:

```shell
mvn -B dependency:copy@provision-database
docker build --platform linux/amd64 -f provision/Dockerfile -t deploy-azure-provision .
pulumi config set provisionImage deploy-azure-provision
```

### Dependency checksums

Every artifact Maven resolves is verified against the SHA-256 checksums in `.mvn/checksums/checksums.sha256`, as in
the backend project: CI fails on an artifact without one, and every build on a mismatch. After adding or upgrading a
dependency or plugin, record the checksums and sort the file:

```shell
mvn verify -Daether.artifactResolver.postProcessor.trustedChecksums.record=true
LC_ALL=C sort -o .mvn/checksums/checksums.sha256 .mvn/checksums/checksums.sha256
```

### Releases

A release is a tag, such as `0.1.0`, with a GitHub release of it. The workflow [Release](.github/workflows/release.yml)
makes it, with the shared workflow of
[the-backend-project/agents](https://github.com/the-backend-project/agents#releasing): every Monday, if a pull request
was merged since the last release, or when someone who can write to the repository starts it, from the Actions tab or
with `/release`. Below 1.0.0 the version is the next minor version if one of the pull requests since the last release
has the label `breaking`, which a pull request that a repository using the library has to adapt to gets, with a
section `## How to adapt`, and the next patch version otherwise. The workflow
[Publish package to GitHub Packages](.github/workflows/maven-deploy.yml), which the release starts, then publishes
with the reusable workflow `publish.yml` of
[the-backend-project/agents](https://github.com/the-backend-project/agents#publishing-a-release): it sets the version
of the pom to the tag, publishes the image provisioning the database as
`ghcr.io/the-backend-project/deploy-azure-provision:<version>`, and then the library, with that image pinned by its
digest as the default of `provisionImage`, and the release opens an issue in each repository of the organization whose
poms use it. The workflow [Build](.github/workflows/build.yml) publishes the image of each commit on `main` as
`ghcr.io/the-backend-project/deploy-azure-provision:main`. The package of the image on ghcr.io must be public, so that
deploying machines pull it without logging in. The pom on `main` keeps the version `0-SNAPSHOT`, which a release doesn't change.
