package app

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path, Paths}
import java.util.Properties
import org.junit.runner.RunWith
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import org.scalatestplus.junit.JUnitRunner
import scala.util.Using

@RunWith(classOf[JUnitRunner])
class BuildAutomationSpec extends AnyFlatSpec with Matchers {

  private val projectRoot: Path = Paths.get(java.lang.System.getProperty("user.dir"))

  private def readIgnorePatterns(path: Path): Set[String] = {
    Files
      .readString(path, StandardCharsets.UTF_8)
      .linesIterator
      .map(_.trim)
      .filter(line => line.nonEmpty && !line.startsWith("#"))
      .toSet
  }

  ".gitignore" should "ignore Gradle build outputs and untracked local artifacts for clean container builds" in {
    val gitignore = projectRoot.resolve(".gitignore")
    val _ = Files.exists(gitignore) shouldBe true
    val patterns = readIgnorePatterns(gitignore)

    val requiredPatterns = Set(
      "/.gradle/"
    , "/build/"
    , "/buildSrc/.gradle/"
    , "/buildSrc/build/"
    , ".tags"
    , "ddns.properties"
    , "AGENTS.md"
    , "GEMINI.md"
    )
    requiredPatterns.foreach { pattern =>
      val _ = withClue(s"Missing required .gitignore pattern '$pattern': ") {
        patterns should contain(pattern)
      }
    }
    patterns should contain("ddns.properties")
  }

  ".dockerignore" should "exclude untracked build/local artifacts and secrets without hiding tracked docs from JGit" in {
    val dockerignore = projectRoot.resolve(".dockerignore")
    val _ = Files.exists(dockerignore) shouldBe true
    val patterns = readIgnorePatterns(dockerignore)

    val requiredExclusions = Set(
      "build/"
    , ".gradle/"
    , "buildSrc/build/"
    , "buildSrc/.gradle/"
    , ".tags"
    , "**/.tags"
    , "AGENTS.md"
    , "GEMINI.md"
    , "ddns.properties"
    )
    requiredExclusions.foreach { pattern =>
      val _ = withClue(s"Missing required .dockerignore pattern '$pattern': ") {
        patterns should contain(pattern)
      }
    }

    val forbiddenTrackedExclusions = Set("*.md", "**/*.md", "README.md", ".gitignore")
    forbiddenTrackedExclusions.foreach { pattern =>
      val _ = withClue(s".dockerignore must not exclude Git-tracked '$pattern': ") {
        patterns should not contain pattern
      }
    }
    patterns should not contain "README.md"
  }

  "gradle.properties" should "enable Gradle caching, parallel execution, and tuned JVM flags" in {
    val propsPath = projectRoot.resolve("gradle.properties")
    val _ = Files.exists(propsPath) shouldBe true
    val props = new Properties()
    Using.resource(Files.newBufferedReader(propsPath, StandardCharsets.UTF_8)) { reader =>
      props.load(reader)
    }

    val _ = props.getProperty("org.gradle.caching") shouldBe "true"
    val _ = props.getProperty("org.gradle.parallel") shouldBe "true"
    val jvmArgs = Option(props.getProperty("org.gradle.jvmargs")).getOrElse("")
    val _ = jvmArgs should include("-XX:+UseParallelGC")
    jvmArgs should include("-XX:+UseCompactObjectHeaders")
  }

  "build.gradle" should "resolve gitVersion once, constrain CVE deps, optimize compile/test/jar tasks, and align heap config" in {
    val buildGradle = Files.readString(projectRoot.resolve("build.gradle"), StandardCharsets.UTF_8)
    val gitVersionCalls = "gitVersion\\(\\)".r.findAllIn(buildGradle).length

    val _ = gitVersionCalls shouldBe 1
    val _ = buildGradle should not include "mvnrepository.com"
    val _ = buildGradle should include("org.eclipse.jgit:org.eclipse.jgit:")
    val _ = buildGradle should include("com.google.guava:guava:")
    val _ = buildGradle should include("tasks.register('verifyCleanVersion')")
    val _ = buildGradle should include("tasks.register('warmDependencyCache')")
    val _ = buildGradle should include("tasks.register('generateVersionProperties')")
    val _ = buildGradle should include("'App-Version': resolvedProjectVersion")
    val _ = buildGradle should include("'Implementation-Version': resolvedProjectVersion")
    val _ = buildGradle should include("requireCleanVersion")
    val _ = buildGradle should include("jsoniter-scala-core_")
    val _ = buildGradle should include("minHeap = 2")
    val _ = buildGradle should include("maxHeap = 16")
    val _ = buildGradle should include("maxNew = 8")
    val _ = buildGradle should include("-Djava.net.preferIPv4Stack=true")
    val _ = buildGradle should include("-Djdk.httpclient.allowRestrictedHeaders=origin")
    val _ = buildGradle should include("-Ybackend-parallelism:")
    val _ = buildGradle should include("maxParallelForks")
    val _ = buildGradle should include("testReportsEnabled")
    buildGradle should include("singleShotCompile")
  }

  "NativeImageTask" should "declare incremental InputFile and OutputFile properties" in {
    val nativeTask = Files.readString(
      projectRoot.resolve("buildSrc/src/main/groovy/compiler/NativeImage.groovy")
    , StandardCharsets.UTF_8
    )
    val _ = nativeTask should include("@InputFile")
    val _ = nativeTask should include("getInputJar()")
    val _ = nativeTask should include("@OutputFile")
    nativeTask should include("getOutputBinary()")
  }

  "Dockerfiles" should "warm Gradle caches, run offline single-shot builds, avoid baking secrets, and modernize runtime stages" in {
    List("Dockerfile.jvm", "Dockerfile.native").foreach { name =>
      val content = Files.readString(projectRoot.resolve(name), StandardCharsets.UTF_8)
      val _ = withClue(s"$name missing warmDependencyCache layer: ") {
        content should include("-PskipGitVersion=true warmDependencyCache")
      }
      val _ = withClue(s"$name missing offline/no-build-cache/single-shot build flags: ") {
        content should include("--offline --no-build-cache --no-watch-fs -PsingleShotCompile=true")
      }
      val _ = withClue(s"$name missing REQUIRE_CLEAN_VERSION arg: ") {
        content should include("ARG REQUIRE_CLEAN_VERSION=false")
      }
      val _ = withClue(s"$name not forwarding requireCleanVersion property to gradle: ") {
        content should include("-PrequireCleanVersion=${REQUIRE_CLEAN_VERSION}")
      }
      val _ = withClue(s"$name missing STOPSIGNAL SIGTERM: ") {
        content should include("STOPSIGNAL SIGTERM")
      }
      val _ = withClue(s"$name must not copy ddns.properties into the image: ") {
        content should not include "ddns.properties"
      }
    }

    val jvmDockerfile = Files.readString(projectRoot.resolve("Dockerfile.jvm"), StandardCharsets.UTF_8)
    val _ = jvmDockerfile should include("ddns-jvm:latest")
    val _ = jvmDockerfile should include("ArchiveClassesAtExit=app-cds.jsa")
    val _ = jvmDockerfile should include("JDK_JAVA_OPTIONS")
    val _ = jvmDockerfile should include("-Djdk.httpclient.allowRestrictedHeaders=origin")
    val _ = jvmDockerfile should include("ENTRYPOINT [ \"java\", \"-jar\", \"ddns.jar\" ]")

    val nativeDockerfile = Files.readString(projectRoot.resolve("Dockerfile.native"), StandardCharsets.UTF_8)
    val _ = nativeDockerfile should include("ddns:latest")
    val _ = nativeDockerfile should include("musl.libc.org")
    val _ = nativeDockerfile should include("zlib.net/fossils/")
    val _ = nativeDockerfile should include("ca-certificates.crt")
    nativeDockerfile should include("/usr/share/zoneinfo")
  }

  "docker-build-test.sh" should "persist Gradle caches and default to incremental tests on latest" in {
    val script = Files.readString(projectRoot.resolve("docker-build-test.sh"), StandardCharsets.UTF_8)
    val _ = script should include("GRADLE_CACHE_VOLUME")
    val _ = script should include(":/root/.gradle")
    val _ = script should include("TAG=${TAG:-latest}")
    script should include("--no-watch-fs")
  }

  "META-INF/native-image" should "consolidate reachability metadata and drop legacy config files" in {
    val metaDir = projectRoot.resolve("src/main/resources/META-INF/native-image")
    val props = Files.readString(metaDir.resolve("app/scant/native-image.properties"), StandardCharsets.UTF_8)
    val _ = props should include("--sun-misc-unsafe-memory-access=allow")
    val _ = props should include("-Djdk.httpclient.allowRestrictedHeaders=origin")

    val metadata = Files.readString(metaDir.resolve("reachability-metadata.json"), StandardCharsets.UTF_8)
    val _ = metadata should include("\"version.properties\"")
    val _ = metadata should include("SSLContextImpl$TLSContext")

    val legacyFiles = List(
      "jni-config.json"
    , "predefined-classes-config.json"
    , "proxy-config.json"
    , "reflect-config.json"
    , "resource-config.json"
    , "serialization-config.json"
    )
    legacyFiles.foreach { fileName =>
      val _ = withClue(s"Legacy native-image config '$fileName' should be removed: ") {
        Files.exists(metaDir.resolve(fileName)) shouldBe false
      }
    }
    Files.exists(metaDir.resolve("reachability-metadata.json")) shouldBe true
  }

  "version.properties" should "match Scant.appVersion and resolve a valid git version" in {
    val streamOpt = Option(getClass.getResourceAsStream("/version.properties"))
    val _ = streamOpt shouldBe defined

    val resourceVersion = streamOpt.flatMap { in =>
      Using.resource(in) { s =>
        val props = new Properties()
        props.load(s)
        Option(props.getProperty("version")).map(_.trim).filter(_.nonEmpty)
      }
    }

    val _ = resourceVersion shouldBe Some(Scant.appVersion)
    val _ = Scant.appVersion should not be "beta-0.0.0"
    Scant.appVersion should not be "unspecified"
  }
}
