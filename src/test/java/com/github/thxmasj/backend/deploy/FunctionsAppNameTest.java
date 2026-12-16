package com.github.thxmasj.backend.deploy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.pulumi.core.Output;
import com.pulumi.resources.ComponentResourceOptions;
import com.pulumi.test.Mocks;
import com.pulumi.test.PulumiTest;
import java.util.HashMap;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;

public class FunctionsAppNameTest {

  private static final String RANDOM_STRING = "random:index/randomString:RandomString";

  // The resources registered, with their inputs
  private final List<Mocks.ResourceArgs> registered = new CopyOnWriteArrayList<>();

  @AfterAll
  static void cleanup() {
    PulumiTest.cleanup();
  }

  @Test
  void theUrlIsKnownBeforeTheAppIsCreated() {
    var values = new AtomicReference<List<String>>();
    name("identity-provider", n -> Output.tuple(n.appName(), n.hostName(), n.url()).applyValue(t -> {
      values.set(List.of(t.t1, t.t2, t.t3));
      return null;
    }));

    assertThat(values.get()).containsExactly(
        "identity-provider-k3x9q0ab",
        "identity-provider-k3x9q0ab.azurewebsites.net",
        "https://identity-provider-k3x9q0ab.azurewebsites.net"
    );
  }

  @Test
  void theSuffixIsLowerCaseLettersAndDigitsNamedAsBefore() {
    name("shop", _ -> null);

    assertThat(registered).filteredOn(r -> r.type.equals(RANDOM_STRING)).singleElement().satisfies(suffix -> {
      assertThat(suffix.name).isEqualTo("shop-suffix");
      assertThat(suffix.inputs)
          .containsEntry("length", 8.0)
          .containsEntry("upper", false)
          .containsEntry("special", false);
    });
  }

  @Test
  void aNameWhichIsntOneAzureTakesIsRefused() {
    assertThatThrownBy(() -> name("Shop", _ -> null)).hasStackTraceContaining("Name must be lower case letters");
  }

  @Test
  void theSuffixWasAChildOfTheFunctionsAppOfTheSameNameAndParent() {
    assertThat(FunctionsAppName.functionsAppUrn("urn:pulumi:dev::demo::tits:azure:FunctionsAppName::shop"))
        .isEqualTo("urn:pulumi:dev::demo::tits:azure:FunctionsApp::shop");
    assertThat(FunctionsAppName.functionsAppUrn("urn:pulumi:dev::demo::my:Stack$tits:azure:FunctionsAppName::shop"))
        .isEqualTo("urn:pulumi:dev::demo::my:Stack$tits:azure:FunctionsApp::shop");
    assertThatThrownBy(() -> FunctionsAppName.functionsAppUrn("urn:pulumi:dev::demo::tits:azure:FunctionsApp::shop"))
        .isInstanceOf(IllegalArgumentException.class);
  }

  /// Makes the name, with mocks giving each random string the result `k3x9q0ab`
  private void name(String name, Function<FunctionsAppName, Output<?>> use) {
    Mocks mocks = args -> {
      registered.add(args);
      var outputs = new HashMap<>(args.inputs);
      if (args.type.equals(RANDOM_STRING))
        outputs.put("result", "k3x9q0ab");
      return CompletableFuture.completedFuture(Mocks.ResourceResult.of(Optional.of(args.name + "-id"), outputs));
    };
    PulumiTest.withMocks(mocks)
        .runTest(_ -> use.apply(new FunctionsAppName(name, ComponentResourceOptions.Empty)))
        .throwOnError();
  }

}
