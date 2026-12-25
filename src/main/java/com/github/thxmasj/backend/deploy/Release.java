package com.github.thxmasj.backend.deploy;

import com.pulumi.Context;
import com.pulumi.core.Output;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.Function;
import java.util.function.UnaryOperator;
import java.util.regex.Pattern;

/// The images of a release of the application, found in the registry the release published them to, so that a program
/// deploys a release by its version, or the latest one, rather than by the digest of each image. Each image is named by
/// a setting of the stack configuration and the package of the release it comes from:
///
/// ```java
/// var images = Release.of(ctx)
///     .image("apiImage", "kibitzer-api")
///     .image("engineImage", "kibitzer-engine")
///     .resolve();
/// String api = images.get("apiImage");
/// ```
///
/// The packages are in the OCI registry of the stack setting `registry`, given with its host and the namespace of the
/// packages, if any, such as `ghcr.io/the-backend-project`, `docker.io/example`, `example.azurecr.io` or
/// `registry.example.com:5000/team`. The release is the tag of the stack setting `release`, or, when it is empty, the highest version tag, `MAJOR.MINOR.PATCH`, that every package
/// the program asks for has, so that a release whose images haven't all been published is skipped rather than
/// half-deployed. Other tags, such as `main`, are ignored. The registry lists the tags of each package with its API,
/// with the credentials `docker login` stored for it, if there are any, or else with an anonymous token.
///
/// An image whose setting is set in the stack configuration is that setting, as it is, such as an image that isn't of
/// the release. The others are `<registry>/<package>:<release>`, pinned by digest with [ContainerImage#pin(String)],
/// so that a [FunctionsApp] and a [ContainerApp] deploy the same image, and a new image pushed with the same tag
/// deploys again.
///
/// [#resolve()] exports the release as the output `release`, if an image is of the release, and each image as an output
/// named after its setting.
///
/// The deployment diagram, see [DeploymentDiagram], makes no lookups: each image of the release is
/// `<registry>/<package>:<release>`, with `release` for a release that isn't set, and without the registry if it isn't
/// set. A test of the program under Pulumi's
/// mocks sets the image settings in its configuration, so that nothing is looked up or pulled.
public final class Release {

  /// A version tag, as a release is tagged
  private static final Pattern VERSION = Pattern.compile("(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)");

  private final Function<String, Optional<String>> settings;
  private final BiConsumer<String, Output<String>> export;
  private final Map<String, String> packages = new LinkedHashMap<>();

  private Release(Function<String, Optional<String>> settings, BiConsumer<String, Output<String>> export) {
    this.settings = key -> settings.apply(key).filter(value -> !value.isBlank());
    this.export = export;
  }

  /// A release read from the stack configuration of the program, which exports its outputs
  public static Release of(Context ctx) {
    return new Release(ctx.config()::get, ctx::export);
  }

  static Release of(Function<String, Optional<String>> settings, BiConsumer<String, Output<String>> export) {
    return new Release(settings, export);
  }

  /// Adds an image
  ///
  /// @param setting the setting of the stack configuration which gives the image instead, when it is set, and the
  ///     output the image is exported as
  /// @param packageName the package of the release the image is, in the registry
  public Release image(String setting, String packageName) {
    if (packages.putIfAbsent(setting, packageName) != null)
      throw new IllegalArgumentException("The image " + setting + " is added twice");
    return this;
  }

  /// Finds the release and pins its images, see [Release]
  public Images resolve() {
    if (DiagramModel.drawing)
      return resolve(null, null);
    return resolve(OciRegistry::tagsOf, ContainerImage::pin);
  }

  /// @param registry the tags of a repository, given with its registry, such as
  ///     `ghcr.io/the-backend-project/hello-world-api`, or none for the deployment diagram
  /// @param pin pins a reference by its digest, as [ContainerImage#pin(String)]
  Images resolve(Function<String, List<String>> registry, UnaryOperator<String> pin) {
    Map<String, String> images = new LinkedHashMap<>();
    List<String> fromRelease = new ArrayList<>();
    packages.forEach((setting, packageName) -> {
      Optional<String> configured = settings.apply(setting);
      if (configured.isPresent())
        images.put(setting, configured.get());
      else
        fromRelease.add(setting);
    });
    Optional<String> release = Optional.empty();
    if (!fromRelease.isEmpty()) {
      // The names of repositories are in lower case, and so are hosts as Docker gives them, as in ghcr.io/<owner> for
      // an owner with capitals
      Optional<String> namespace = settings.apply("registry")
          .map(r -> r.strip().replaceFirst("/+$", "").toLowerCase(Locale.ROOT));
      List<String> repositories = fromRelease.stream()
          // The diagram shows the package without a registry when it isn't set
          .map(setting -> namespace.map(n -> n + "/").orElse("") + packages.get(setting))
          .toList();
      String tag;
      if (registry == null) {
        tag = settings.apply("release").orElse("release");
      } else {
        if (namespace.isEmpty())
          throw new IllegalArgumentException("Set registry, the registry of the packages with their namespace, such as"
              + " ghcr.io/<owner>, to find " + String.join(", ", packages(fromRelease)) + ", or set "
              + String.join(", ", fromRelease) + " to the image itself");
        String host = namespace.get().split("/", 2)[0];
        if (namespace.get().contains("://"))
          throw new IllegalArgumentException("registry is given without a scheme, as in "
              + namespace.get().substring(namespace.get().indexOf("://") + 3) + ", not " + namespace.get());
        if (!OciRegistry.isHost(host))
          throw new IllegalArgumentException("registry must begin with the host of the registry, such as ghcr.io/"
              + namespace.get() + " or docker.io/" + namespace.get() + ", not " + namespace.get());
        tag = settings.apply("release").orElseGet(() -> latest(registry, repositories));
      }
      for (int i = 0; i < fromRelease.size(); i++) {
        String reference = repositories.get(i) + ":" + tag;
        images.put(fromRelease.get(i), registry == null ? reference : pin.apply(reference));
      }
      release = Optional.of(tag);
    }
    release.ifPresent(tag -> export.accept("release", Output.of(tag)));
    Map<String, String> ordered = new LinkedHashMap<>();
    packages.keySet().forEach(setting -> ordered.put(setting, images.get(setting)));
    ordered.forEach((setting, image) -> export.accept(setting, Output.of(image)));
    return new Images(release, ordered);
  }

  private List<String> packages(List<String> settings) {
    return settings.stream().map(packages::get).toList();
  }

  /// The highest version tag that every repository has
  static String latest(Function<String, List<String>> registry, List<String> repositories) {
    Set<String> common = null;
    for (String repository : repositories) {
      Set<String> versions = new HashSet<>();
      for (String tag : registry.apply(repository))
        if (VERSION.matcher(tag).matches())
          versions.add(tag);
      if (common == null)
        common = versions;
      else
        common.retainAll(versions);
    }
    return common.stream()
        .max(Comparator.comparing(Release::version, Release::compare))
        .orElseThrow(() -> new IllegalStateException("No release has all of " + repositories
            + ": none has a version tag, MAJOR.MINOR.PATCH, that all of them have. Set release to the tag of one."));
  }

  private static int[] version(String tag) {
    var matcher = VERSION.matcher(tag);
    if (!matcher.matches())
      throw new IllegalArgumentException(tag);
    return new int[] {Integer.parseInt(matcher.group(1)), Integer.parseInt(matcher.group(2)),
        Integer.parseInt(matcher.group(3))};
  }

  private static int compare(int[] a, int[] b) {
    for (int i = 0; i < a.length; i++)
      if (a[i] != b[i])
        return Integer.compare(a[i], b[i]);
    return 0;
  }

  /// The images of a release
  ///
  /// @param release the tag of the release, if any of the images is of it
  /// @param images each image by its setting
  public record Images(Optional<String> release, Map<String, String> images) {

    public Images {
      images = Collections.unmodifiableMap(new LinkedHashMap<>(images));
    }

    /// The image of the setting
    public String get(String setting) {
      String image = images.get(setting);
      if (image == null)
        throw new IllegalArgumentException("No image " + setting + " was added to the release");
      return image;
    }

  }

}
