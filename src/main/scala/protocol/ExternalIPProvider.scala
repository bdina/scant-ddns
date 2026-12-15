package protocol

import java.net.InetAddress
import java.util.Properties
import scala.concurrent.Future

trait ExternalIPProvider {
  def address(): Option[InetAddress]
}

case object ExternalIPProvider extends app.ScantLogging {

  lazy val upnp: ExternalIPProvider = UPnPExternalIPProvider()
  lazy val opendns: ExternalIPProvider = OpenDNSExternalIPProvider()
  lazy val edgerouter: ExternalIPProvider = EdgeRouterExternalIPProvider()

  def selectProvider(props: Properties): ExternalIPProvider = {
    props.getProperty("ip.provider", "upnp").trim.toLowerCase match {
      case "edgerouter" =>
        logger.info("CONFIGURED for EdgeRouter external IP provider")
        edgerouter
      case "upnp" =>
        logger.info("CONFIGURED for UPnP external IP provider")
        upnp
      case "opendns" =>
        logger.info("CONFIGURED for OpenDNS external IP provider")
        opendns
      case other =>
        logger.warning(s"Unknown ip.provider '$other' - falling back to UPnP external IP provider")
        upnp
    }
  }

  def isFailoverEnabled(props: Properties): Boolean = {
    props.getProperty("ip.provider.failover", "true").trim.toBooleanOption.getOrElse(true)
  }

  def apply(): ExternalIPProvider = selectProvider(app.Scant.configuration())

  def failover(
      primary: ExternalIPProvider = apply()
    , secondary: ExternalIPProvider = opendns
    , enableFailover: Boolean = isFailoverEnabled(app.Scant.configuration())
  ): Future[Option[InetAddress]] = {
    Future {
      primary.address() match {
        case res @ Some(_) => res
        case None if enableFailover && (primary ne secondary) =>
          logger.info("FAILOVER to use secondary external IP provider to find IP")
          secondary.address()
        case None =>
          None
      }
    }(using concurrent.BlockingExecutionContext.executionContext)
  }
}
