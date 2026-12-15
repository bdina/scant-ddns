package app

object Scant extends ScantLogging with SystemManagement {
  import java.nio.file.{Files, Path, Paths, StandardOpenOption}
  import java.util.Properties
  import app.network._
  import scala.util.Using

  private[app] def configurationPath(): Path = {
    Paths.get(sys.props.getOrElse("ddns.properties", "ddns.properties"))
  }

  private[app] def loadConfiguration(path: Path): Properties = {
    val properties = new Properties()
    Using.resource(Files.newInputStream(path, StandardOpenOption.READ)) { fin =>
      properties.load(fin)
    }
    properties
  }

  private lazy val loadedConfiguration: Properties = loadConfiguration(configurationPath())
  def configuration(): Properties = loadedConfiguration

  def hostAndDomain(): (Host, Domain) = {
    val config = configuration()
    val host = config.getProperty("ddns.host")
    val domain = config.getProperty("ddns.domain")
    (Host(host), Domain(domain))
  }

  def logMemoryStats(): Unit = {
    val stats = memoryStats
    logger.info(s"MEMORY - Used ${stats.used} MB :: Free ${stats.free} MB :: Total ${stats.total} MB :: Max ${stats.max} MB")
  }

  val greeting = s"Scant DDNS $appVersion: a hardly sufficient Dynamic DNS updater"
  override def toString() = greeting

  import protocol._
  private lazy val hostDomain: (Host, Domain) = hostAndDomain()
  private def host: Host = hostDomain._1
  private def domain: Domain = hostDomain._2
  private lazy val dnsProvider: DNSProvider = SimpleDNSProvider()
  private lazy val ddnsProvider: DDNSProvider = NamecheapDDNSProvider()

  import java.net.InetAddress
  import scala.concurrent.Future

  def update()(implicit ec: scala.concurrent.ExecutionContext): Future[Unit] = {
    logMemoryStats()
    val hostIp = ExternalIPProvider.failover()
    val dnsIp = DNSProvider.dns_lookup(host, domain)(using dnsProvider)
    hostIp.zip(dnsIp).map {
      case (Some(externalAddress: InetAddress), Some(dnsAddress: InetAddress)) if (dnsAddress != externalAddress) =>
        logger.info(s"updating DDNS via $ddnsProvider")
        ddnsProvider.update(host, domain, externalAddress)
      case (Some(_), Some(_)) =>
        logger.info("nothing to update")
      case (None, Some(_)) =>
        logger.severe("unable to fetch external IP!")
      case (Some(_), None) =>
        logger.severe("unable to fetch host record")
      case (None, None) =>
        logger.severe("unable to fetch external IP and host record")
    }.recover {
      case exception => logger.severe(s"unable to process: ${exception.getMessage}")
    }
  }

  private[app] def isVersionFlag(args: Array[String]): Boolean = {
    args.contains("--version") || args.contains("-v")
  }

  private[app] def isDaemonFlag(args: Array[String]): Boolean = {
    args.length == 1 && args(0) == "-d"
  }

  private[app] def isOnceFlag(args: Array[String]): Boolean = {
    args.isEmpty || (args.length == 1 && (args(0) == "--once" || args(0).isEmpty))
  }

  def main(args: Array[String]): Unit = {
    if (isVersionFlag(args)) {
      println(greeting)
    } else {
      val daemon = isDaemonFlag(args)

      logger.info(s"Start $this ($availableProcessors cpu cores) - dns provider $dnsProvider :: ddns provider $ddnsProvider (runtime $runtimeVersion)")

      if (!daemon) {
        implicit val ec: scala.concurrent.ExecutionContext = scala.concurrent.ExecutionContext.global
        import scala.concurrent.Await
        import scala.concurrent.duration._
        try {
          Await.result(update(), 15.seconds)
        } finally {
          concurrent.BlockingExecutionContext.shutdown()
        }
      } else {
        val factory = concurrent.ScheduledExecutionContext.ScheduledThreadFactory()
        implicit val ec: concurrent.ScheduledExecutionContext = concurrent.ScheduledExecutionContext(corePoolSize = 1, threadFactory = factory)

        import scala.concurrent.duration._
        val duration = 1.minutes
        val delay = 0.seconds

        logger.info(s"running deamonized - scheduled task to execute on $duration duration after $delay delay")
        val _ = ec.scheduleAtFixedRate(period = duration, initialDelay = delay) { update() }
        Runtime.getRuntime.addShutdownHook(new Thread(() => {
          ec.shutdown(timeout = 5)
          concurrent.BlockingExecutionContext.shutdown()
        }))
      }
    }
  }
}
