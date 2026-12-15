package protocol

import java.net.InetAddress
import java.util.Properties
import java.util.concurrent.atomic.AtomicInteger
import org.junit.runner.RunWith
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import org.scalatestplus.junit.JUnitRunner
import scala.concurrent.duration._

@RunWith(classOf[JUnitRunner])
class ExternalIPProviderSpec extends AnyFlatSpec with Matchers {
  private case class StubExternalIPProvider(value: Option[InetAddress]) extends ExternalIPProvider {
    override def address(): Option[InetAddress] = value
  }

  "ExternalIPProvider.failover" should "return primary provider result when present" in {
    val primary = StubExternalIPProvider(Some(InetAddress.getByName("203.0.113.1")))
    val secondary = StubExternalIPProvider(Some(InetAddress.getByName("203.0.113.2")))

    scala.concurrent.Await.result(ExternalIPProvider.failover(primary, secondary), 2.seconds) shouldBe
      Some(InetAddress.getByName("203.0.113.1"))
  }

  it should "fallback to secondary provider when primary has no result" in {
    val primary = StubExternalIPProvider(None)
    val secondary = StubExternalIPProvider(Some(InetAddress.getByName("203.0.113.2")))

    scala.concurrent.Await.result(ExternalIPProvider.failover(primary, secondary), 2.seconds) shouldBe
      Some(InetAddress.getByName("203.0.113.2"))
  }

  it should "not invoke secondary provider when failover is disabled" in {
    val secondaryCalls = new AtomicInteger(0)
    val primary = StubExternalIPProvider(None)
    val secondary = new ExternalIPProvider {
      override def address(): Option[InetAddress] = {
        val _ = secondaryCalls.incrementAndGet()
        Some(InetAddress.getByName("203.0.113.2"))
      }
    }

    val _ = scala.concurrent.Await.result(
      ExternalIPProvider.failover(primary, secondary, enableFailover = false)
    , 2.seconds
    ) shouldBe None
    secondaryCalls.get() shouldBe 0
  }

  it should "not invoke provider twice when primary and secondary are the same instance" in {
    val calls = new AtomicInteger(0)
    val sameProvider = new ExternalIPProvider {
      override def address(): Option[InetAddress] = {
        val _ = calls.incrementAndGet()
        None
      }
    }

    val _ = scala.concurrent.Await.result(
      ExternalIPProvider.failover(sameProvider, sameProvider, enableFailover = true)
    , 2.seconds
    ) shouldBe None
    calls.get() shouldBe 1
  }

  it should "evaluate on blocking execution context threads" in {
    @volatile var executingThread = ""
    val primary = new ExternalIPProvider {
      override def address(): Option[InetAddress] = {
        executingThread = Thread.currentThread().getName
        Some(InetAddress.getByName("203.0.113.1"))
      }
    }

    val _ = scala.concurrent.Await.result(ExternalIPProvider.failover(primary), 2.seconds) shouldBe
      Some(InetAddress.getByName("203.0.113.1"))
    executingThread.startsWith("scant-blocking-io-") shouldBe true
  }

  "ExternalIPProvider.selectProvider" should "select edgerouter, upnp, or opendns from properties" in {
    val edgeProps = new Properties()
    val _ = edgeProps.setProperty("ip.provider", "edgerouter")
    val _ = ExternalIPProvider.selectProvider(edgeProps) shouldBe ExternalIPProvider.edgerouter

    val upnpProps = new Properties()
    val _ = upnpProps.setProperty("ip.provider", "upnp")
    val _ = ExternalIPProvider.selectProvider(upnpProps) shouldBe ExternalIPProvider.upnp

    val unknownProps = new Properties()
    val _ = unknownProps.setProperty("ip.provider", "unknown")
    val _ = ExternalIPProvider.selectProvider(unknownProps) shouldBe ExternalIPProvider.upnp

    val noFailoverProps = new Properties()
    val _ = noFailoverProps.setProperty("ip.provider.failover", "false")
    val _ = ExternalIPProvider.isFailoverEnabled(noFailoverProps) shouldBe false
    ExternalIPProvider.isFailoverEnabled(new Properties()) shouldBe true
  }
}
