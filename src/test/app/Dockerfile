# Builds the test application as a native executable linked with glibc, and packages it in an image from scratch, as
# the apps of the backend project are built. bin/test-application.sh builds it, with the SQL Server driver of the pom in
# the build context lib:
#
#   docker build --platform linux/amd64 --build-context lib=target/test-application/lib \
#     -t test-application src/test/app

# GraalVM Community 25 (multi-arch index digest), as the hello world demo of the backend project is built with
FROM ghcr.io/graalvm/native-image-community:25i5-25.0.5.0.3-ol10@sha256:2800b5bd11cbb9bf11c92591d05ea37d9a735522bdc0e86827302d998843ad79 AS build

WORKDIR /src
COPY --from=lib . lib/
COPY TestApplication.java .
COPY META-INF classes/META-INF/
RUN javac -cp 'lib/*' -d classes TestApplication.java

# NATIVE_IMAGE_OPTS passes extra options to native-image. bin/test-application.sh sets it to -Ob (quick build mode),
# which builds faster but optimizes less.
ARG NATIVE_IMAGE_OPTS=

# --static-nolibc links everything but glibc statically. glibc and the dynamic loader are copied into the image, which
# the deployment packages with the executable.
RUN mkdir -p /rootfs \
 && native-image \
      ${NATIVE_IMAGE_OPTS} \
      --static-nolibc \
      -march=compatibility \
      -cp "classes:$(echo lib/*.jar | tr ' ' ':')" \
      -o /rootfs/test-application \
      TestApplication \
 && ldd /rootfs/test-application | grep -o '/[^ ]*' | xargs -I{} cp --parents -L {} /rootfs \
 && mkdir -m 1777 /rootfs/tmp

FROM scratch
COPY --from=build /rootfs /
USER 65532:65532
EXPOSE 8080
ENTRYPOINT ["/test-application"]
