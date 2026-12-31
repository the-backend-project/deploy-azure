#!/bin/sh
# Runs the tests with TestApplicationTest, which deploys the test application of this repository locally, the way the
# deployment to Azure does, and ProvisionImageTest, which runs the image provisioning the database the same way. The
# test application, in src/test/app, does what the README requires of an application without a database, and nothing
# more:
#
# 1. Builds the test application's image for linux/amd64. The native image is built in quick build mode (-Ob), unless
#    NATIVE_IMAGE_OPTS says otherwise. With TEST_IMAGE set to the image of another application, the test deploys that
#    instead, and pulls it if it isn't in the local Docker engine, as a deployment does. It gets no database, so it must
#    serve without one, and its HTTP endpoint / is expected to answer 200.
# 2. Builds the image provisioning the database, provision/Dockerfile, for linux/amd64 as deploy-azure-provision, the
#    same way, with mssql-jdbc copied from the Maven repository first.
# 3. Runs mvn verify with the images, passing on the arguments of this script.
#
# Needs Docker, and a linux/amd64 machine, as the function packages run on the machine itself.
set -eu
cd "$(dirname "$0")/.."

if [ -n "${TEST_IMAGE:-}" ]; then
  image=$TEST_IMAGE
else
  image=test-application
  docker build --platform linux/amd64 --build-arg NATIVE_IMAGE_OPTS="${NATIVE_IMAGE_OPTS:--Ob}" -t "$image" src/test/app
fi

mvn -B dependency:copy@provision-database "$@"
docker build --platform linux/amd64 --build-arg NATIVE_IMAGE_OPTS="${NATIVE_IMAGE_OPTS:--Ob}" \
  -f provision/Dockerfile -t deploy-azure-provision .

mvn -B verify -DtestImage="$image" -DprovisionTestImage=deploy-azure-provision "$@"
