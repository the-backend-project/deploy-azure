#!/bin/sh
# Runs the tests with TestApplicationTest, which deploys the test application of this repository locally, the way the
# deployment to Azure does. The test application, in src/test/app, does what the README requires of an application,
# and nothing more:
#
# 1. Builds the test application's image for linux/amd64, with the SQL Server driver of the pom. The native image is
#    built in quick build mode (-Ob), unless NATIVE_IMAGE_OPTS says otherwise. With TEST_IMAGE set to the image of
#    another application, such as ghcr.io/the-backend-project/hello-world-api@sha256:..., the test deploys that
#    instead, and pulls it if it isn't in the local Docker engine, as a deployment does. Its migrate admin process gets
#    the database of the test application, and its HTTP endpoint / is expected to answer 200.
# 2. Starts SQL Server on port 11435 (DATABASE_PORT), in the container deploy-azure-mssql, and sets up the test
#    application's database: a login for the migrate admin process which may only create schemas and tables, and one
#    for the application, member of the role the migrate admin process grants access to.
# 3. Runs mvn verify with the image, passing on the arguments of this script, and removes the server again.
#
# Needs Docker, and a linux/amd64 machine, as the function package runs on the machine itself.
set -eu
cd "$(dirname "$0")/.."

if [ -n "${TEST_IMAGE:-}" ]; then
  image=$TEST_IMAGE
else
  image=test-application
  # The SQL Server driver of the pom, verified against the checksums as every artifact the build resolves
  rm -rf target/test-application/lib
  mvn -B -q dependency:copy-dependencies -DincludeArtifactIds=mssql-jdbc \
    -DoutputDirectory=target/test-application/lib
  docker build --platform linux/amd64 --build-arg NATIVE_IMAGE_OPTS="${NATIVE_IMAGE_OPTS:--Ob}" \
    --build-context lib=target/test-application/lib -t "$image" src/test/app
fi

# The Azure SQL Database container, as the backend project tests with
server=mcr.microsoft.com/mssql/azure-sql-db-server:latest@sha256:a3591ad6a6b0e47e768de141cd211c0bef2bf0b739cec0ff21b777894d6b411a
container=deploy-azure-mssql
export DATABASE_PORT="${DATABASE_PORT:-11435}"
# The passwords are random, and only used by this run. They must have characters of three of the classes uppercase,
# lowercase, digits and symbols, which the fixed prefix provides.
password="Aa0$(openssl rand -hex 16)"
export TEST_DATABASE=test_application
export TEST_ROLE=TestApplication
export TEST_ADMIN_USER=test_application_admin
export TEST_ADMIN_PASSWORD="Aa0$(openssl rand -hex 16)"
export TEST_USER=test_application
export TEST_PASSWORD="Aa0$(openssl rand -hex 16)"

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

docker cp src/test/app/database/init-server.sql "$container:/tmp/init-server.sql"
docker cp src/test/app/database/init-database.sql "$container:/tmp/init-database.sql"
# The server takes a while to start. sqlcmd reads the passwords of the scripts from the environment.
sqlcmd() {
  docker exec \
    --env=SQLCMDPASSWORD="$password" \
    --env=TEST_ADMIN_PASSWORD \
    --env=TEST_PASSWORD \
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
sqlcmd -d "$TEST_DATABASE" -i /tmp/init-database.sql

mvn -B verify -DtestImage="$image" "$@"
