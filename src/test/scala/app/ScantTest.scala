package app

import java.nio.file.Paths
import org.junit.runner.RunWith
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import org.scalatestplus.junit.JUnitRunner

@RunWith(classOf[JUnitRunner])
class ScantSpec extends AnyFlatSpec with Matchers {
  "Scant.configuration" should "load configuration once and return cached properties" in {
    val first = Scant.configuration()
    val second = Scant.configuration()

    (first eq second) shouldBe true
  }

  "Scant.loadConfiguration" should "load properties from an explicit path" in {
    val props = Scant.loadConfiguration(Paths.get("src/main/resources/ddns.properties.sample"))

    props.getProperty("dns.server.ip") shouldBe "8.8.8.8"
  }

  "Scant CLI flags" should "recognize version, daemon, and one-shot invocations" in {
    val _ = Scant.isVersionFlag(Array("--version")) shouldBe true
    val _ = Scant.isVersionFlag(Array("-v")) shouldBe true
    val _ = Scant.isVersionFlag(Array("-d")) shouldBe false

    val _ = Scant.isDaemonFlag(Array("-d")) shouldBe true
    val _ = Scant.isDaemonFlag(Array("--once")) shouldBe false
    val _ = Scant.isDaemonFlag(Array.empty[String]) shouldBe false

    val _ = Scant.isOnceFlag(Array("--once")) shouldBe true
    val _ = Scant.isOnceFlag(Array("")) shouldBe true
    val _ = Scant.isOnceFlag(Array.empty[String]) shouldBe true
    Scant.isOnceFlag(Array("-d")) shouldBe false
  }

  "Scant.greeting" should "include the resolved application version" in {
    val _ = Scant.appVersion should not be "beta-0.0.0"
    Scant.greeting should include(Scant.appVersion)
  }
}
