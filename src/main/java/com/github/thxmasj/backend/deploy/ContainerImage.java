package com.github.thxmasj.backend.deploy;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;

/// A container image in the local Docker engine. The application is distributed as an image, whose file system is
/// repackaged for Azure Functions, for the application and for its migrate admin process. An image that isn't in the
/// local Docker engine is pulled, such as one a release published to a registry. A [ContainerApp] runs the image
/// itself, from its registry, pinned by its digest, see [#pin(String)].
///
/// @param entrypoint the entry point of the image, which arguments given when running it are passed to
/// @param cmd the arguments passed to the entry point when running the image without arguments
public record ContainerImage(String id, String platform, List<String> entrypoint, List<String> cmd) {

  /// The platform Azure Functions runs on
  public static final String PLATFORM = "linux/amd64";

  /// Inspects the image in the local Docker engine, pulling it for [#PLATFORM] first if it isn't there
  ///
  /// @param reference a reference to the image as Docker takes it, such as `hello-world-api`, or one in a registry,
  ///     pinned by digest as in `ghcr.io/the-backend-project/hello-world-api@sha256:...`
  public static ContainerImage inspect(String reference) {
    return inspect(reference, new Docker() {
      @Override
      public String run(String... arguments) {
        return docker(arguments);
      }

      @Override
      public Optional<String> tryRun(String... arguments) {
        return ContainerImage.tryRun(command(arguments));
      }
    });
  }

  static ContainerImage inspect(String reference, Docker docker) {
    // An image may lack Entrypoint or Cmd altogether, which index gives as nothing rather than failing on, as
    // .Config.Cmd does with some Docker engines. Each argument is on a line of its own, after E for the entry point
    // or C for Cmd.
    String format = "{{.Id}}\n{{.Os}}/{{.Architecture}}\n"
        + "{{range index .Config \"Entrypoint\"}}E {{println .}}{{end}}{{range index .Config \"Cmd\"}}C {{println .}}{{end}}";
    Optional<String> output = docker.tryRun("image", "inspect", "--format", format, reference);
    if (output.isPresent())
      return parse(reference, output.get());
    System.err.println("Pulling " + reference + " for " + PLATFORM);
    docker.run("pull", "--platform", PLATFORM, reference);
    return parse(reference, docker.run("image", "inspect", "--format", format, reference));
  }

  /// The image in its registry, pinned by its digest, as in `ghcr.io/example/engine@sha256:...`, so that a container app
  /// runs the image the deployment saw, and a new image pushed with the same tag makes a new revision. A reference
  /// with a digest is pinned already, and is given back as it is, without Docker. One with a tag, or none, is pulled
  /// for [#PLATFORM], always, to find the digest the registry has for it now, which fails for an image that is only
  /// local: push it first.
  ///
  /// @param reference a reference to the image in a registry, as Docker takes it
  public static String pin(String reference) {
    return pin(reference, new Docker() {
      @Override
      public String run(String... arguments) {
        return docker(arguments);
      }

      @Override
      public Optional<String> tryRun(String... arguments) {
        return ContainerImage.tryRun(command(arguments));
      }
    });
  }

  static String pin(String reference, Docker docker) {
    if (reference.contains("@sha256:"))
      return reference;
    System.err.println("Pulling " + reference + " for " + PLATFORM + " to pin it by its digest");
    if (docker.tryRun("pull", "--platform", PLATFORM, reference).isEmpty())
      throw new IllegalArgumentException("Image " + reference + " could not be pulled from its registry, which a"
          + " container app pulls it from: push it to a registry, give it by its name there, and log in to the"
          + " registry with docker login if it is private");
    // Fails for another platform
    inspect(reference, docker);
    // Docker gives the repositories of Docker Hub without docker.io/ and library/
    String repository = repository(reference).replaceFirst("^docker\\.io/", "").replaceFirst("^library/", "");
    return docker.run("image", "inspect", "--format", "{{range .RepoDigests}}{{println .}}{{end}}", reference)
        .lines()
        .filter(digest -> repository(digest).equals(repository))
        .findFirst()
        .orElseThrow(() -> new IllegalStateException("Image " + reference + " has no digest of " + repository));
  }

  /// The repository of a reference, without its tag or digest, as in `ghcr.io/example/engine` for
  /// `ghcr.io/example/engine:1.0`
  static String repository(String reference) {
    String name = reference.contains("@") ? reference.substring(0, reference.indexOf('@')) : reference;
    int tag = name.lastIndexOf(':');
    return tag > name.lastIndexOf('/') ? name.substring(0, tag) : name;
  }

  /// The host of the registry of a reference, as Docker reads it: its first part if that has a dot or a port, or is
  /// `localhost`, or else Docker Hub's, as in `ghcr.io` for `ghcr.io/example/engine:1.0` and `docker.io` for
  /// `nginx:1`
  static String registry(String reference) {
    int slash = reference.indexOf('/');
    if (slash > 0 && OciRegistry.isHost(reference.substring(0, slash)))
      return reference.substring(0, slash);
    return OciRegistry.DOCKER_HUB;
  }

  /// The Docker CLI
  interface Docker {

    /// Runs `docker` with the arguments, failing if it fails
    ///
    /// @return what it wrote to stdout
    String run(String... arguments);

    /// Runs `docker` with the arguments, without showing what it writes to stderr
    ///
    /// @return what it wrote to stdout, or nothing if it failed
    Optional<String> tryRun(String... arguments);

  }

  /// @param output the id, the platform, and each argument of the entry point and Cmd on a line of its own, after `E `
  ///     or `C `, followed by the line break Docker adds
  static ContainerImage parse(String reference, String output) {
    String withoutLastLineBreak = output.endsWith("\n") ? output.substring(0, output.length() - 1) : output;
    List<String> lines = withoutLastLineBreak.lines().toList();
    List<String> arguments = lines.subList(2, lines.size());
    ContainerImage image = new ContainerImage(
        lines.get(0),
        lines.get(1),
        arguments.stream().filter(a -> a.startsWith("E ")).map(a -> a.substring(2)).toList(),
        arguments.stream().filter(a -> a.startsWith("C ")).map(a -> a.substring(2)).toList()
    );
    if (!image.platform().equals(PLATFORM))
      throw new IllegalArgumentException("Image " + reference + " is for " + image.platform() + ", not " + PLATFORM
          + ". Build or pull it with --platform " + PLATFORM + ".");
    return image;
  }

  /// The command the image runs without arguments: the entry point followed by Cmd
  public List<String> command() {
    return Stream.concat(entrypoint.stream(), cmd.stream()).toList();
  }

  /// The command the image runs with the given arguments, which replace Cmd as with `docker run`
  public List<String> command(List<String> arguments) {
    return Stream.concat(entrypoint.stream(), arguments.stream()).toList();
  }

  /// Extracts the file system of the image into an empty directory
  public void export(Path directory) {
    try {
      deleteRecursively(directory);
      Files.createDirectories(directory);
      Path tar = directory.resolveSibling(directory.getFileName() + ".tar");
      String container = docker("create", "--platform", PLATFORM, id).strip();
      try {
        docker("export", "--output", tar.toString(), container);
      } finally {
        docker("rm", container);
      }
      run(List.of("tar", "-x", "-f", tar.toString(), "-C", directory.toString()));
      Files.delete(tar);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  /// Deletes a directory extracted from an image, whose directories may be read-only, as `lib64` is in some images
  static void deleteRecursively(Path directory) throws IOException {
    if (!Files.exists(directory, LinkOption.NOFOLLOW_LINKS))
      return;
    List<Path> paths;
    try (Stream<Path> walk = Files.walk(directory)) {
      paths = walk.toList();
    }
    // A file can only be deleted from a writable directory
    for (Path path : paths)
      if (Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS) && !path.toFile().setWritable(true, true))
        throw new IOException("Failed to make " + path + " writable");
    for (Path path : paths.reversed())
      Files.delete(path);
  }

  private static String docker(String... arguments) {
    return run(command(arguments));
  }

  private static List<String> command(String... arguments) {
    List<String> command = new ArrayList<>(List.of("docker"));
    command.addAll(List.of(arguments));
    return command;
  }

  private static Optional<String> tryRun(List<String> command) {
    try {
      Process process = new ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.DISCARD).start();
      String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
      return process.waitFor() == 0 ? Optional.of(output) : Optional.empty();
    } catch (IOException e) {
      throw new UncheckedIOException("Failed to run " + String.join(" ", command), e);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(e);
    }
  }

  private static String run(List<String> command) {
    try {
      Process process = new ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.INHERIT).start();
      String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
      if (process.waitFor() != 0)
        throw new IllegalStateException(String.join(" ", command) + " failed with exit code " + process.exitValue());
      return output;
    } catch (IOException e) {
      throw new UncheckedIOException("Failed to run " + String.join(" ", command), e);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(e);
    }
  }

}
