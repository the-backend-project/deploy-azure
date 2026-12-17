#!/bin/sh
# Runs the tests with HelloWorldTest, which deploys the hello world demo of the backend libraries locally, the way the
# deployment to Azure does. The demo is that of the release in backend.version of the pom:
#
# 1. Builds the demo's image for linux/amd64 from the release's tag, in target/backend-<version>. The native image is
#    built in quick build mode (-Ob), unless NATIVE_IMAGE_OPTS says otherwise. With HELLO_WORLD_IMAGE set to an image
#    the release published, such as ghcr.io/the-backend-project/hello-world-api@sha256:..., the test uses that instead,
#    and pulls it if it isn't in the local Docker engine, as a deployment does.
# 2. Starts SQL Server on port 11435 (DATABASE_PORT), in the container deploy-azure-mssql, and sets up the demo's
#    database with the demo's own scripts: a login for the migrate admin process which may only create schemas and
#    tables, and one for the application, member of the role the migrate admin process grants access to.
# 3. Runs mvn verify with the image, passing on the arguments of this script, and removes the server again.
#
# Needs Docker, and a linux/amd64 machine, as the function package runs on the machine itself.
set -eu
cd "$(dirname "$0")/.."

version=$(sed -n 's:.*<backend.version>\(.*\)</backend.version>.*:\1:p' pom.xml)
backend=target/backend-$version
if [ ! -d "$backend" ]; then
  git clone --quiet --depth 1 --branch "$version" https://github.com/the-backend-project/backend.git "$backend"
fi
demo=$backend/modules/apps/hello-world
if [ -n "${HELLO_WORLD_IMAGE:-}" ]; then
  image=$HELLO_WORLD_IMAGE
else
  image=hello-world-api:$version
  docker build --platform linux/amd64 --build-arg NATIVE_IMAGE_OPTS="${NATIVE_IMAGE_OPTS:--Ob}" \
    -f "$demo/api/Dockerfile" -t "$image" "$backend"
fi

# The server the demo runs with, as its compose.yaml has it
server=$(sed -n 's/^ *image: \(mcr\.microsoft\.com\/mssql\/.*\)$/\1/p' "$demo/compose.yaml" | head -n 1)
container=deploy-azure-mssql
export DATABASE_PORT="${DATABASE_PORT:-11435}"
# The passwords are random, and only used by this run. They must have characters of three of the classes uppercase,
# lowercase, digits and symbols, which the fixed prefix provides.
password="Aa0$(openssl rand -hex 16)"
export HELLO_WORLD_DATABASE=hello_world
export HELLO_WORLD_ROLE=HelloWorld
export HELLO_WORLD_ADMIN_USER=hello_world_admin
export HELLO_WORLD_ADMIN_PASSWORD="Aa0$(openssl rand -hex 16)"
export HELLO_WORLD_USER=hello_world
export HELLO_WORLD_PASSWORD="Aa0$(openssl rand -hex 16)"
export HELLO_WORLD_BACKOFFICE_PASSWORD="Aa0$(openssl rand -hex 16)"

docker rm -f "$container" > /dev/null 2>&1 || true
docker run \
  --rm \
  --detach \
  --name="$container" \
  --publish="$DATABASE_PORT:1433" \
  --env=ACCEPT_EULA=Y \
  --env=MSSQL_SA_PASSWORD="$password" \
  "$server" > /dev/null
# The server's log is shown if the run fails, as removing the container removes the log
trap 'status=$?; [ $status -eq 0 ] || docker logs --tail 50 "$container" >&2; docker rm -f "$container" > /dev/null 2>&1; exit $status' EXIT
trap 'exit 130' INT TERM

docker cp "$demo/database/init-server.sql" "$container:/tmp/init-server.sql"
docker cp "$demo/database/init-database.sql" "$container:/tmp/init-database.sql"
# The server takes a while to start. sqlcmd reads the passwords of the scripts from the environment.
sqlcmd() {
  docker exec \
    --env=SQLCMDPASSWORD="$password" \
    --env=HELLO_WORLD_ADMIN_PASSWORD \
    --env=HELLO_WORLD_PASSWORD \
    --env=HELLO_WORLD_BACKOFFICE_PASSWORD \
    "$container" /opt/mssql-tools18/bin/sqlcmd -C -b -S localhost -U sa "$@"
}
attempts=0
until sqlcmd -i /tmp/init-server.sql > /dev/null 2>&1; do
  attempts=$((attempts + 1))
  if [ $attempts -ge 120 ]; then
    echo "SQL Server did not start within 2 minutes" >&2
    sqlcmd -i /tmp/init-server.sql
  fi
  sleep 1
done
sqlcmd -d "$HELLO_WORLD_DATABASE" -i /tmp/init-database.sql

mvn -B verify -DhelloWorldImage="$image" "$@"
