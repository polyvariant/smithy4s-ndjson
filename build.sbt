ThisBuild / tlBaseVersion := "0.5"
ThisBuild / organization := "org.polyvariant"
ThisBuild / organizationName := "Polyvariant"
ThisBuild / startYear := Some(2026)
ThisBuild / licenses := Seq(License.Apache2)
ThisBuild / developers := List(tlGitHubDev("kubukoz", "Jakub Kozłowski"))

ThisBuild / githubWorkflowPublishTargetBranches := Seq(
  RefPredicate.Equals(Ref.Branch("main")),
  RefPredicate.StartsWith(Ref.Tag("v")),
)

ThisBuild / scalaVersion := "3.3.9"
ThisBuild / tlJdkRelease := Some(17)
ThisBuild / githubWorkflowJavaVersions := Seq(JavaSpec.temurin("17"))
ThisBuild / tlFatalWarnings := false
ThisBuild / resolvers += Resolver.sonatypeCentralSnapshots

ThisBuild / mergifyStewardConfig ~= (_.map(_.withMergeMinors(true)))

// Smithy sources are formatted too (`smithyFmtAll` to fix), checked alongside scalafmt in the
// same sbt invocation rather than as a job of its own — it's fast, and a formatting failure is
// worth reporting all at once.
ThisBuild / githubWorkflowBuild ~= {
  _.map {
    case step: WorkflowStep.Sbt if step.name.exists(_.contains("formatting")) =>
      step.withCommands(step.commands :+ "smithyFmtCheckAll")
    case other => other
  }
}

val smithy4sVersion = "0.19.14"
// Only the generated trait classes need this, and only against the stable parts of the model API
// (`AbstractTrait`, `ShapeId`, `Node`). A consumer whose build also pulls an older smithy-model —
// via alloy, say — resolves to the newer of the two, which is the direction Smithy tooling
// supports: a newer model library reads older models.
val smithyVersion = "1.75.1"
// Only needed to resolve the `alloy#*` shape IDs in the protocol's trait list at trait-codegen
// time; it is not a dependency of anything published. Keep at or above the alloy that the smithy4s
// version above builds against, so the trait list can't name a trait that smithy4s doesn't know.
val alloyVersion = "0.3.42"
val http4sVersion = "0.23.39"
val fs2Version = "3.16.0"
// Newer than the one smithy4s-json brings: before 2.46.0, jsoniter writes corrupted JSON on Scala
// Native 0.5.14 (https://github.com/plokhotnyuk/jsoniter-scala/issues/1530). Can be removed once
// smithy4s depends on 2.46.0 or later.
val jsoniterVersion = "2.46.0"
val weaverVersion = "0.13.2"
val smithyTransformationsVersion = "1.2.1"

val commonSettings = Seq(
  scalacOptions ++= Seq(
    "-no-indent",
    "-Wunused:all",
  )
)

/** The protocol itself: the `org.polyvariant.ndjson#ndjsonRestJson` trait, and nothing else.
  *
  * Published as a plain Java artifact (no Scala suffix, no Scala library) because a protocol
  * definition is not Scala-specific: it is consumed by `smithy-build`, by Smithy CLI validators,
  * and by codegen for any language — none of which should have to pick a Scala version to depend on
  * it. Scala users get it transitively via `http4s` below.
  *
  * `SmithyTraitCodegenPlugin` generates the Java trait classes from the model and packages the
  * `.smithy` file under `META-INF/smithy`, so the trait resolves off the classpath.
  */
lazy val protocol = project
  .in(file("modules/protocol"))
  .enablePlugins(SmithyTraitCodegenPlugin)
  .settings(
    name := "smithy4s-ndjson-protocol",
    // No previous release to check against yet — and note that 0.3.0 is *not* one: this module
    // dropped out of that release when it was briefly aggregated from `rootJVM` instead of the
    // root that `tlCiRelease` publishes (see `root` at the bottom of this file). So the first
    // version to compare against is whichever release next publishes it.
    //
    // Note this is `tlMimaPreviousVersions := Set.empty`
    // and *not* `disablePlugins(MimaPlugin)`: sbt-typelevel's `TypelevelPlugin` transitively
    // requires `MimaPlugin`, so disabling the latter also switches off `TypelevelSonatypePlugin` —
    // which is what sets `publishTo`. The module then fails to publish with "Repository for
    // publishing is not specified", but only on a release run, long after CI has gone green.
    tlMimaPreviousVersions := Set.empty,
    crossPaths := false,
    autoScalaLibrary := false,
    // The trait's `@protocolDefinition` list names `alloy#*` traits (it mirrors
    // `alloy#simpleRestJson`), so alloy's model has to be on the path for the shape IDs to resolve
    // while the trait is generated.
    //
    // `Provided`, because this is a build-time model input and nothing else: the generated Java
    // class references no alloy type, and a consumer of this artifact loads the trait from
    // `META-INF/smithy`, where the list is already flat strings. The plugin appends this list to
    // `libraryDependencies` verbatim and then finds the jar by scanning `update`, so the scope has
    // to be one that still resolves — `Provided` does, while staying out of the published POM's
    // compile scope. Left unscoped, every consumer of a protocol artifact would inherit alloy.
    smithyTraitCodegenDependencies := List(
      "com.disneystreaming.alloy" % "alloy-core" % alloyVersion % Provided
    ),
    // The generated Java trait classes extend Smithy's own `AbstractTrait`, so the model library
    // is needed to compile them — and by anything loading the trait through Smithy's ModelAssembler.
    libraryDependencies += "software.amazon.smithy" % "smithy-model" % smithyVersion,
    // javadoc rejects the lint flags sbt-typelevel passes to javac (`-Xlint:all` is not a javadoc
    // option), so the doc task gets a pared-down set. Only `-source` survives, to keep the
    // generated docs on the same language level as the compiled classes.
    Compile / doc / javacOptions := Seq("-source", tlJdkRelease.value.fold("11")(_.toString)),
    smithyTraitCodegenJavaPackage := "org.polyvariant.ndjson",
    smithyTraitCodegenNamespace := "org.polyvariant.ndjson",
  )

/** Puts `protocol`'s trait on the codegen model path, using the in-build artifact rather than a
  * resolved one.
  *
  * `smithy4sInternalDependenciesAsJars` doesn't include jars from the "smithy4s" configuration, so
  * an ordinary `dependsOn` isn't enough — this is the in-build equivalent of a `% Smithy4s`-scoped
  * dependency, and it is what lets the modules below build against an unreleased protocol change in
  * the same commit — including the very first one, before the protocol has ever been published.
  *
  * Downstream users need none of this: the trait reaches them on the ordinary classpath via
  * `META-INF/smithy`, pulled in by `core`'s `smithy4sDependencies` manifest entry.
  */
lazy val buildTimeProtocolDependency =
  Compile / smithy4sInternalDependenciesAsJars ++=
    (protocol / Compile / fullClasspathAsJars).value.map(_.data)

/** Puts the OpenAPI extension on the codegen model path, so that this build's own smithy4s codegen
  * writes an OpenAPI spec for the fixtures' `TestService` — the spec `openapi`'s tests assert on.
  *
  * Only the extension's own jar, not its classpath: that would add alloy and smithy-openapi, which
  * the code generator already provides. Referenced by id rather than through the `openapi` value:
  * `openapi`'s tests depend on these fixtures, so the two values would otherwise each need the
  * other to initialise.
  */
lazy val openapiOnModelPath =
  Compile / smithy4sInternalDependenciesAsJars +=
    (LocalProject("openapi") / Compile / packageBin).value

/** Keeps the protocol namespace from being generated a second time.
  *
  * The trait has to be on the model path of every module that runs codegen (an annotated service
  * can't be read without it), but only `core` should emit Scala for it — otherwise each consumer
  * gets its own copy of `org.polyvariant.ndjson.NdjsonRestJson` and downstream classpaths end up
  * with duplicates of one fully-qualified class.
  *
  * This uses the deprecated sbt key rather than its suggested replacement, the `smithy4sCodegen`
  * Smithy metadata, on purpose: metadata applies to the assembled model as a whole, so declaring
  * the exclusion in the protocol's own `.smithy` would also suppress generation in `core`, which is
  * the one module that must generate it. The two sources are unioned, not overridden, so there is
  * no per-module way to express this in metadata. Revisit if the key is actually removed.
  */
lazy val protocolGeneratedByCore =
  Compile / smithy4sExcludedNamespaces := List("org.polyvariant.ndjson")

/** Records the protocol as a smithy-level dependency of `core` in its jar manifest, so a downstream
  * build pulls the trait onto its own codegen model path automatically.
  *
  * The smithy4s plugin does this for you, but only for dependencies declared `% Smithy4s` in
  * `libraryDependencies` — which an in-build module can't be, since nothing has published the
  * current snapshot yet and the `% Smithy4s` entry would fail to resolve. So the entry is written
  * directly; see https://github.com/disneystreaming/smithy4s/issues/1749 for the sbt setting that
  * would make this unnecessary.
  *
  * The value format is the plugin's own (`moduleIdEncode`): comma-separated `org:name:revision`,
  * with no Scala suffix because `protocol` sets `crossPaths := false`. `packageOptions` is appended
  * to rather than assigned, so the plugin's own entry for `core`'s external `% Smithy4s`
  * dependencies (currently none) would survive alongside this one.
  */
lazy val protocolManifestEntry =
  Compile / packageBin / packageOptions += {
    val manifest = new java.util.jar.Manifest()
    manifest.getMainAttributes().put(java.util.jar.Attributes.Name.MANIFEST_VERSION, "1.0")
    manifest
      .getMainAttributes()
      .putValue(
        "smithy4sDependencies",
        s"org.polyvariant:smithy4s-ndjson-protocol:${version.value}",
      )
    Package.JarManifest(manifest)
  }

/** Points codegen at the Smithy sources in the shared (`CrossType.Pure`) source base.
  *
  * `smithy4sInputDirs` is derived from `sourceDirectory`, which a crossProject makes platform-local
  * — so under `CrossType.Pure` it resolves to `modules/X/.jvm/src/main/smithy` and
  * `modules/X/.native/src/main/smithy`, neither of which exists. A Smithy model is not
  * platform-specific, so both platforms read the one copy at `modules/X/src/main/smithy` instead.
  *
  * The `src_managed` entry is kept: the plugin appends generated Smithy there per platform, and
  * dropping it would break codegen that produces Smithy as an intermediate.
  */
lazy val sharedSmithySources =
  Compile / smithy4sInputDirs := Seq(
    (ThisProject / baseDirectory).value.getParentFile() / "src" / "main" / "smithy",
    (Compile / sourceManaged).value / "smithy",
  )

/** The generated Scala view of the protocol trait: `org.polyvariant.ndjson.NdjsonRestJson`.
  *
  * Its own module because that class must be generated exactly once in the build. Generating it
  * from both `http4s` and `testFixtures` — which is what happened while each ran codegen over the
  * protocol namespace itself — puts two copies of the same fully-qualified class on a downstream
  * classpath.
  *
  * Note this deliberately does NOT `.dependsOn(protocol)`. `protocol` is a Java-only artifact
  * (`crossPaths := false`, `autoScalaLibrary := false`), so a project dependency would pin this
  * module — and everything downstream of it — to the JVM, which is what makes the Native
  * cross-build below possible; it would also put a suffix-less artifact in the published POM. The
  * trait is a build-time input only: it reaches codegen via `buildTimeProtocolDependency` (as a
  * classpath of jars, which has no platform), and reaches downstream builds as the
  * `smithy4sDependencies` manifest entry written by `protocolManifestEntry`.
  */
lazy val core = crossProject(JVMPlatform, NativePlatform)
  .crossType(CrossType.Pure)
  .in(file("modules/core"))
  .enablePlugins(Smithy4sCodegenPlugin)
  .settings(
    name := "smithy4s-ndjson-core",
    commonSettings,
    tlMimaPreviousVersions := Set.empty,
    libraryDependencies += "com.disneystreaming.smithy4s" %%% "smithy4s-core" % smithy4sVersion,
    sharedSmithySources,
    buildTimeProtocolDependency,
    protocolManifestEntry,
  )

/** The http4s interpreter for the protocol: `NdjsonRestJsonBuilder`, the counterpart to smithy4s's
  * `SimpleRestJsonBuilder` for services that stream.
  */
lazy val http4s = crossProject(JVMPlatform, NativePlatform)
  .crossType(CrossType.Pure)
  .in(file("modules/http4s"))
  .enablePlugins(Smithy4sCodegenPlugin)
  .dependsOn(core, testFixtures % Test)
  .settings(
    name := "smithy4s-ndjson-http4s",
    commonSettings,
    libraryDependencies ++= Seq(
      "com.disneystreaming.smithy4s" %%% "smithy4s-core" % smithy4sVersion,
      "com.disneystreaming.smithy4s" %%% "smithy4s-json" % smithy4sVersion,
      "com.github.plokhotnyuk.jsoniter-scala" %%% "jsoniter-scala-core" % jsoniterVersion,
      "com.disneystreaming.smithy4s" %%% "smithy4s-http4s" % smithy4sVersion,
      "org.http4s" %%% "http4s-core" % http4sVersion,
      "co.fs2" %%% "fs2-core" % fs2Version,
      "org.typelevel" %%% "weaver-cats" % weaverVersion % Test,
      "org.http4s" %%% "http4s-dsl" % http4sVersion % Test,
    ),
    sharedSmithySources,
    buildTimeProtocolDependency,
    protocolGeneratedByCore,
  )

/** OpenAPI for `ndjsonRestJson` services: a Smithy-to-OpenAPI extension, which alloy's conversion —
  * the one smithy4s runs during codegen — discovers through `ServiceLoader` on the model path.
  *
  * Plain Java with no Scala suffix, like `protocol`, because it runs inside whatever generates the
  * code: sbt 1 on Scala 2.12, sbt 2 on Scala 3, Mill, the smithy4s CLI — each on its own Scala
  * build of alloy. It only calls alloy through Java signatures, so one artifact serves them all.
  * Its tests hold that: it is compiled against alloy's Scala 3 build, while the specs they read are
  * written by this build's codegen, which runs on Scala 2.12.
  *
  * alloy and smithy-openapi are `Provided`: anything that would load this already has both, and
  * smithy4s keeps model-path jars its own classloader provides off the loader it adds them to, so
  * shipping them would only be a second copy.
  */
lazy val openapi = project
  .in(file("modules/openapi"))
  .dependsOn(protocol, testFixtures.jvm % Test)
  .settings(
    name := "smithy4s-ndjson-openapi",
    commonSettings,
    tlMimaPreviousVersions := Set.empty,
    crossPaths := false,
    autoScalaLibrary := false,
    libraryDependencies ++= Seq(
      "com.disneystreaming.alloy" %% "alloy-openapi" % alloyVersion % Provided,
      "software.amazon.smithy" % "smithy-openapi" % smithyVersion % Provided,
      "org.typelevel" %% "weaver-cats" % weaverVersion % Test,
    ),
    // As for `protocol`: javadoc rejects the lint flags sbt-typelevel passes to javac.
    Compile / doc / javacOptions := Seq("-source", tlJdkRelease.value.fold("11")(_.toString)),
  )

/** A service exercising every shape the protocol admits (binary in, NDJSON out, plain JSON,
  * metadata bindings), so the interpreter is tested against real codegen output rather than a
  * hand-written stand-in.
  *
  * Its own module because the smithy4s sbt plugin only wires codegen into `Compile` — a
  * `Test / smithy4sInputDirs` in `http4s` is accepted but never runs. Keeping it separate also
  * keeps the fixtures out of the published jar.
  */
lazy val testFixtures = crossProject(JVMPlatform, NativePlatform)
  .crossType(CrossType.Pure)
  .in(file("modules/testfixtures"))
  .enablePlugins(Smithy4sCodegenPlugin)
  .disablePlugins(MimaPlugin)
  .dependsOn(core)
  .settings(
    name := "smithy4s-ndjson-testfixtures",
    commonSettings,
    publish / skip := true,
    sharedSmithySources,
    buildTimeProtocolDependency,
    protocolGeneratedByCore,
    openapiOnModelPath,
  )

/** The protocol's compliance tests: a Smithy model of an `@ndjsonRestJson` service whose operations
  * carry `smithy.test` cases (`@httpRequestTests`, `@httpResponseTests`, `@eventStreamTests`), and
  * nothing else.
  *
  * Published, plain Java with no Scala suffix, for the same reason as `protocol`: the cases
  * describe the wire format, not this interpreter, so an implementation in any language can load
  * them off its classpath and check itself against them — `alloy-protocol-tests` is the precedent.
  * `complianceTests` below runs them against `NdjsonRestJsonBuilder`.
  *
  * alloy and the test traits are ordinary dependencies, not `Provided`: the model can't be loaded
  * without either, so whoever reads it needs both on the same path.
  */
lazy val protocolTests = project
  .in(file("modules/protocol-tests"))
  .dependsOn(protocol)
  .settings(
    name := "smithy4s-ndjson-protocol-tests",
    tlMimaPreviousVersions := Set.empty,
    crossPaths := false,
    autoScalaLibrary := false,
    libraryDependencies ++= Seq(
      "software.amazon.smithy" % "smithy-protocol-test-traits" % smithyVersion,
      "com.disneystreaming.alloy" % "alloy-core" % alloyVersion,
    ),
  )

/** Runs `protocolTests`' cases against `NdjsonRestJsonBuilder`, as the server they describe.
  *
  * Codegen reads the cases' model off `protocolTests`' jar, so the service under test is ordinary
  * generated code, and `@httpRequestTests` / `@httpResponseTests` arrive as its hints
  * (`smithy.test.*`, whose Scala classes come pre-generated in `smithy4s-compliance-tests`). Only
  * the cases' own namespace is generated here.
  *
  * Unpublished, and JVM only: the cases are platform-independent data, and the interpreter is the
  * same code on Native.
  */
lazy val complianceTests = project
  .in(file("modules/compliance-tests"))
  .enablePlugins(Smithy4sCodegenPlugin)
  .disablePlugins(MimaPlugin)
  .dependsOn(http4s.jvm)
  .settings(
    name := "smithy4s-ndjson-compliance-tests",
    commonSettings,
    publish / skip := true,
    libraryDependencies ++= Seq(
      "com.disneystreaming.smithy4s" %% "smithy4s-compliance-tests" % smithy4sVersion,
      "software.amazon.smithy" % "smithy-protocol-test-traits" % smithyVersion % Smithy4s,
      "org.typelevel" %% "weaver-cats" % weaverVersion % Test,
    ),
    buildTimeProtocolDependency,
    Compile / smithy4sInternalDependenciesAsJars += (protocolTests / Compile / packageBin).value,
    // Strips `@eventStreamTests` before codegen, which can't render them as hints — configured,
    // and explained, in this module's `codegen.smithy`. The tests read those cases from the model.
    libraryDependencies +=
      "org.polyvariant.smithy-transformations" % "transformation" % smithyTransformationsVersion % Smithy4s,
    Compile / smithy4sModelTransformers := List("removeTraits"),
    Compile / smithy4sAllowedNamespaces := List("org.polyvariant.ndjson.compliance"),
  )
  // On the test classpath, so the model — `@eventStreamTests` included — can be loaded from it.
  .dependsOn(protocolTests % Test)
  .settings(
    // Loaded alongside the cases, because Smithy requires a case's ID to be unique across every
    // model loaded together: an implementation running alloy's suite too would otherwise fail to
    // load both, which loading them here catches first.
    libraryDependencies += "com.disneystreaming.alloy" % "alloy-protocol-tests" % alloyVersion % Test
  )

/** `protocol` is aggregated by the root, exactly as it was before the Native cross-build.
  *
  * `tlCrossRootProject.aggregate` takes cross-projects; a plain project goes through `.configure`,
  * which attaches it to the top-level `root` and to each platform root alike. The top-level one is
  * what matters: `sbt tlCiRelease` publishes from `root`, so anything not aggregated there is
  * silently left out of the release.
  *
  * That is not hypothetical. 0.3.0 shipped `core` and `http4s` without `smithy4s-ndjson-protocol`,
  * because this was briefly attached to `rootJVM` alone — an attempt to stop the Native `Test` job
  * rebuilding a Java jar the JVM job already builds. That duplicate build is real but cheap;
  * dropping an artifact from a release is neither, and sbt offers no way to subtract an aggregate
  * from one platform root after the fact. So the redundant build stays.
  *
  * The Native modules see the trait regardless: it reaches their codegen through
  * `buildTimeProtocolDependency`, a direct classpath reference that needs no aggregation.
  *
  * `openapi` and `protocolTests` are plain Java projects too, so they are attached the same way. So
  * is `complianceTests`, which means the Native job runs it a second time, on the JVM — the same
  * trade as above, taken for the same reason.
  */
lazy val root = tlCrossRootProject
  .aggregate(core, http4s, testFixtures)
  .configure(_.aggregate(protocol, openapi, protocolTests, complianceTests))
