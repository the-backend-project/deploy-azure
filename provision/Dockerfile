# Builds the image of the provisioning of the database, ProvisionDatabase as a native executable linked with glibc, in
# an image from scratch, as the apps of the backend project are built. The deployment runs it in a function app of its
# own, as a custom handler, see ProvisionDatabase. A release publishes it, see .github/workflows/maven-deploy.yml. Build
# from the repository root, after copying mssql-jdbc into target/provision with Maven:
#
#   mvn -B dependency:copy@provision-database
#   docker build --platform linux/amd64 -f provision/Dockerfile -t deploy-azure-provision .
#
# ProvisionDatabase is compiled alone, against mssql-jdbc at the version of pom.xml, rather than by Maven, which would
# download all of Pulumi. Maven copies the jar from its repository, which CI restores from its cache, and verifies it
# against its checksum in .mvn/checksums, which the build checks again, rather than downloading it from Maven Central.

# GraalVM Community 25 (multi-arch index digest), as the hello world demo of the backend project is built with
FROM ghcr.io/graalvm/native-image-community:25i5-25.0.5.0.3-ol10@sha256:2800b5bd11cbb9bf11c92591d05ea37d9a735522bdc0e86827302d998843ad79 AS build

WORKDIR /src
COPY pom.xml .mvn/checksums/checksums.sha256 target/provision/mssql-jdbc.jar ./
RUN version=$(grep -A1 '<artifactId>mssql-jdbc</artifactId>' pom.xml | sed -n 's|.*<version>\(.*\)</version>.*|\1|p' | head -1) \
 && test -n "$version" \
 && jar=com/microsoft/sqlserver/mssql-jdbc/$version/mssql-jdbc-$version.jar \
 && checksum=$(grep "  $jar\$" checksums.sha256 | cut -d' ' -f1) \
 && test -n "$checksum" \
 && echo "$checksum  mssql-jdbc.jar" | sha256sum -c -
COPY src/main/java/com/github/thxmasj/backend/deploy/ProvisionDatabase.java .
COPY provision/reachability-metadata.json classes/META-INF/native-image/com.github.thxmasj.backend.deploy/provision/
RUN javac -cp mssql-jdbc.jar -d classes ProvisionDatabase.java

# NATIVE_IMAGE_OPTS passes extra options to native-image. bin/test-application.sh sets it to -Ob (quick build mode),
# which builds faster but optimizes less. A release doesn't.
ARG NATIVE_IMAGE_OPTS=

# --static-nolibc links everything but glibc statically. glibc and the dynamic loader are copied into the image, which
# the deployment packages with the executable.
RUN mkdir -p /rootfs \
 && native-image \
      ${NATIVE_IMAGE_OPTS} \
      --static-nolibc \
      -march=compatibility \
      -cp classes:mssql-jdbc.jar \
      -o /rootfs/provision-database \
      com.github.thxmasj.backend.deploy.ProvisionDatabase \
 && ldd /rootfs/provision-database | grep -o '/[^ ]*' | xargs -I{} cp --parents -L {} /rootfs \
 && mkdir -m 1777 /rootfs/tmp

FROM scratch
COPY --from=build /rootfs /
USER 65532:65532
ENTRYPOINT ["/provision-database"]
