#!/bin/sh
# Sets up what a GitHub Actions workflow needs to deploy a Pulumi program with deploy-azure, without passwords. Run it
# once for each repository and environment, logged in with `az login` to the subscription as an Owner, and with `gh`
# logged in as an admin of the repository. Running it again adds only what is missing, and replaces the subject of the
# federated credential if the repository's subject claims have changed. See "Deploying from GitHub Actions" in the
# README.
#
#   bin/bootstrap-github.sh <owner>/<repository> [environment] [region]
#
# The environment defaults to azure, and the region to swedencentral. It registers the resource providers it needs,
# Microsoft.Storage and Microsoft.KeyVault, and creates, in a resource group of its own:
#
# - a storage account with a container for Pulumi's state, which Pulumi reads with the login of the Azure CLI,
# - a Key Vault with a key that encrypts the secrets of the stacks' configuration,
#
# and an app registration in Microsoft Entra ID, with a service principal which:
#
# - the workflows of the environment log in as with OpenID Connect, through a federated credential whose subject
#   begins as GitHub says the repository's tokens do, which immutable subject claims change,
# - may create resources (Contributor) and role assignments (Role Based Access Control Administrator) in the
#   subscription, as the deployment does, and read and write the state and use the key.
#
# Then it creates the environment in the repository, and sets its variables AZURE_CLIENT_ID, AZURE_TENANT_ID,
# AZURE_SUBSCRIPTION_ID, PULUMI_BACKEND_URL and PULUMI_SECRETS_PROVIDER, which the reusable workflow deploy-azure.yml of
# the-backend-project/agents reads.
set -e
[ -n "$1" ] || { echo "Usage: bin/bootstrap-github.sh <owner>/<repository> [environment] [region]" >&2; exit 2; }
repository=$1
environment=${2:-azure}
region=${3:-swedencentral}

# GitHub says how the subject of the repository's OIDC tokens begins: repo:<owner>/<repository>, or, with immutable
# subject claims, with the IDs of the owner and the repository as well. A custom template has claims of its own.
oidc="repos/$repository/actions/oidc/customization/sub"
[ "$(gh api "$oidc" --jq '.use_default != false')" = true ] || {
  echo "$repository has a custom template for the subject of its OIDC tokens, which this script doesn't support" >&2
  exit 1
}
prefix=$(gh api "$oidc" --jq '.sub_claim_prefix // ""')
subject="${prefix:-repo:$repository}:environment:$environment"

subscription=$(az account show --query id --output tsv)
tenant=$(az account show --query tenantId --output tsv)
me=$(az ad signed-in-user show --query id --output tsv)
# The names of the storage account and the vault are globally unique: lower case letters and digits, at most 24
# sha256sum on Linux, shasum on macOS
sha256() { if command -v sha256sum > /dev/null; then sha256sum; else shasum -a 256; fi; }
suffix=$(printf '%s %s %s' "$subscription" "$repository" "$environment" | sha256 | cut -c1-12)
name=$(printf '%s-%s' "$(basename "$repository")" "$environment" | tr -c 'a-zA-Z0-9-\n' '-')
group="deploy-$name"
storage="pulumi$suffix"
vault="pulumi$suffix"
container=pulumi-state
key=pulumi
app="github-$(echo "$repository" | tr / -)-$environment"

# Assigns the role to the principal at the scope, unless it has it
assign() {
  role=$1 principal=$2 type=$3 scope=$4
  if [ -z "$(az role assignment list --assignee "$principal" --role "$role" --scope "$scope" --query '[0].id' --output tsv)" ]; then
    az role assignment create --assignee-object-id "$principal" --assignee-principal-type "$type" \
      --role "$role" --scope "$scope" --output none
    echo "Assigned $role at $scope"
  fi
}

# Registering a resource provider is free, and does nothing if the subscription has it already
for namespace in Microsoft.Storage Microsoft.KeyVault; do
  echo "Resource provider $namespace"
  az provider register --namespace "$namespace" --wait --output none
done

echo "Resource group $group in $region"
az group create --name "$group" --location "$region" --output none

echo "Storage account $storage, container $container"
az storage account show --name "$storage" --resource-group "$group" --output none 2>/dev/null \
  || az storage account create --name "$storage" --resource-group "$group" --location "$region" \
    --sku Standard_LRS --kind StorageV2 --min-tls-version TLS1_2 --allow-blob-public-access false \
    --allow-shared-key-access false --output none
storageId=$(az storage account show --name "$storage" --resource-group "$group" --query id --output tsv)
assign "Storage Blob Data Contributor" "$me" User "$storageId"
# A new role assignment takes a while to apply
for i in $(seq 30); do
  az storage container create --name "$container" --account-name "$storage" --auth-mode login --output none 2>/dev/null \
    && break
  [ "$i" = 30 ] && { echo "Could not create the container $container" >&2; exit 1; }
  sleep 10
done

echo "Key Vault $vault, key $key"
az keyvault show --name "$vault" --resource-group "$group" --output none 2>/dev/null \
  || az keyvault create --name "$vault" --resource-group "$group" --location "$region" \
    --enable-rbac-authorization true --retention-days 7 --output none
vaultId=$(az keyvault show --name "$vault" --resource-group "$group" --query id --output tsv)
assign "Key Vault Crypto Officer" "$me" User "$vaultId"
for i in $(seq 30); do
  az keyvault key show --vault-name "$vault" --name "$key" --output none 2>/dev/null \
    || az keyvault key create --vault-name "$vault" --name "$key" --kty RSA --size 2048 --output none 2>/dev/null \
    && break
  [ "$i" = 30 ] && { echo "Could not create the key $key" >&2; exit 1; }
  sleep 10
done

echo "App registration $app"
clientId=$(az ad app list --display-name "$app" --query '[0].appId' --output tsv)
[ -n "$clientId" ] || clientId=$(az ad app create --display-name "$app" --query appId --output tsv)
principal=$(az ad sp show --id "$clientId" --query id --output tsv 2>/dev/null) \
  || principal=$(az ad sp create --id "$clientId" --query id --output tsv)
# One credential per environment: a rerun replaces a credential with another subject, as one made before the repository
# had immutable subject claims
credential="github-$environment"
existing=$(az ad app federated-credential list --id "$clientId" --query "[?name=='$credential'].subject" --output tsv)
if [ "$existing" != "$subject" ]; then
  parameters="{
    \"name\": \"$credential\",
    \"issuer\": \"https://token.actions.githubusercontent.com\",
    \"subject\": \"$subject\",
    \"audiences\": [\"api://AzureADTokenExchange\"]
  }"
  if [ -z "$existing" ]; then
    az ad app federated-credential create --id "$clientId" --output none --parameters "$parameters"
  else
    az ad app federated-credential update --id "$clientId" --federated-credential-id "$credential" --output none \
      --parameters "$parameters"
  fi
  echo "Federated credential $credential for $subject"
fi
assign Contributor "$principal" ServicePrincipal "/subscriptions/$subscription"
assign "Role Based Access Control Administrator" "$principal" ServicePrincipal "/subscriptions/$subscription"
assign "Storage Blob Data Contributor" "$principal" ServicePrincipal "$storageId"
assign "Key Vault Crypto User" "$principal" ServicePrincipal "$vaultId"

echo "Environment $environment of $repository"
gh api --method PUT "repos/$repository/environments/$environment" --silent
set_variable() {
  gh variable set "$1" --repo "$repository" --env "$environment" --body "$2"
}
set_variable AZURE_CLIENT_ID "$clientId"
set_variable AZURE_TENANT_ID "$tenant"
set_variable AZURE_SUBSCRIPTION_ID "$subscription"
set_variable PULUMI_BACKEND_URL "azblob://$container?storage_account=$storage"
set_variable PULUMI_SECRETS_PROVIDER "azurekeyvault://$vault.vault.azure.net/keys/$key"

echo "Done. Log in to the same backend from your own machine with:"
echo "  az login && pulumi login 'azblob://$container?storage_account=$storage'"
echo "and create a stack with: pulumi stack init <stack> --secrets-provider 'azurekeyvault://$vault.vault.azure.net/keys/$key'"
