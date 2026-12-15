package protocol

import com.github.plokhotnyuk.jsoniter_scala.core.{JsonReader, JsonValueCodec, JsonWriter, ReaderConfig, readFromSubArray}
import java.net.{Inet4Address, InetAddress, Socket, URI, URLEncoder}
import java.net.http.{HttpClient, HttpRequest, HttpResponse, WebSocket}
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.cert.{CertificateException, X509Certificate}
import java.time.Duration
import java.util.{HexFormat, Properties}
import java.util.concurrent.{CompletableFuture, CompletionStage, TimeUnit}
import java.util.concurrent.atomic.AtomicReference
import java.util.logging.Logger
import javax.net.ssl.{SSLContext, SSLEngine, TrustManager, X509ExtendedTrustManager}
import scala.jdk.CollectionConverters._
import scala.util.{Failure, Success, Try}

enum EdgeRouterTlsMode {
  case SystemCa
  case PinnedSha256(expected: Array[Byte])
  case Insecure
}

final case class EdgeRouterConfig(
    host: String
  , port: Int = EdgeRouterConfig.DefaultPort
  , username: String
  , password: String
  , wanInterface: String = EdgeRouterConfig.DefaultWanInterface
  , allowPrivateIp: Boolean = false
  , tlsMode: EdgeRouterTlsMode = EdgeRouterTlsMode.SystemCa
) {
  def hostHeader: String = {
    if (port == EdgeRouterConfig.DefaultPort) host else s"$host:$port"
  }

  def loginUri: URI = URI.create(s"https://$hostHeader/")
  def statsWebSocketUri: URI = URI.create(s"wss://$hostHeader/ws/stats")
  def originHeader: String = s"https://$hostHeader"

  override def toString(): String = {
    val tlsLabel = tlsMode match {
      case EdgeRouterTlsMode.SystemCa => "system-ca"
      case EdgeRouterTlsMode.PinnedSha256(_) => "pinned-sha256"
      case EdgeRouterTlsMode.Insecure => "insecure"
    }
    s"EdgeRouterConfig(host=$host, port=$port, username=$username, password=<redacted>, wanInterface=$wanInterface, allowPrivateIp=$allowPrivateIp, tlsMode=$tlsLabel)"
  }
}

object EdgeRouterConfig {
  final val DefaultPort: Int = 443
  final val DefaultWanInterface: String = "eth0"

  private val ColonHexFormat: HexFormat = HexFormat.of().withDelimiter(":")

  def formatSha256(bytes: Array[Byte]): String = ColonHexFormat.formatHex(bytes)

  def parseSha256Hex(raw: String): Either[String, Array[Byte]] = {
    val normalized = raw.replace(":", "").replace("-", "").replaceAll("\\s+", "").toLowerCase
    if (normalized.length != 64) {
      Left(s"Invalid router.tls.sha256 length (${normalized.length} hex chars; expected 64)")
    } else {
      Try(HexFormat.of().parseHex(normalized)) match {
        case Success(bytes) if bytes.length == 32 => Right(bytes)
        case _ => Left("Invalid router.tls.sha256 hex format")
      }
    }
  }

  def fromProperties(props: Properties): Either[String, EdgeRouterConfig] = {
    val host = Option(props.getProperty("router.ip")).map(_.trim).filter(_.nonEmpty)
    val username = Option(props.getProperty("router.username")).map(_.trim).filter(_.nonEmpty)
    val password = Option(props.getProperty("router.password")).filter(_.nonEmpty)
    val portRaw = Option(props.getProperty("router.port")).map(_.trim).filter(_.nonEmpty)
    val wanIf = Option(props.getProperty("router.wan.interface")).map(_.trim).filter(_.nonEmpty).getOrElse(DefaultWanInterface)
    val allowPrivate = Option(props.getProperty("router.wan.allow.private")).map(_.trim).flatMap(_.toBooleanOption).getOrElse(false)
    val sha256Raw = Option(props.getProperty("router.tls.sha256")).map(_.trim).filter(_.nonEmpty)
    val insecure = Option(props.getProperty("router.tls.insecure")).map(_.trim).flatMap(_.toBooleanOption).getOrElse(false)

    val portEither: Either[String, Int] = portRaw match {
      case None => Right(DefaultPort)
      case Some(p) =>
        p.toIntOption.filter(v => v >= 1 && v <= 65535).toRight(s"Invalid router.port '$p'")
    }

    val tlsEither: Either[String, EdgeRouterTlsMode] = sha256Raw match {
      case Some(hex) => parseSha256Hex(hex).map(EdgeRouterTlsMode.PinnedSha256(_))
      case None if insecure => Right(EdgeRouterTlsMode.Insecure)
      case None => Right(EdgeRouterTlsMode.SystemCa)
    }

    for {
      h <- host.toRight("Missing required property 'router.ip'")
      u <- username.toRight("Missing required property 'router.username'")
      pw <- password.toRight("Missing required property 'router.password'")
      port <- portEither
      tls <- tlsEither
    } yield {
      EdgeRouterConfig(
        host = h
      , port = port
      , username = u
      , password = pw
      , wanInterface = wanIf
      , allowPrivateIp = allowPrivate
      , tlsMode = tls
      )
    }
  }
}

object EdgeRouterTls {
  def certificateSha256(cert: X509Certificate): Array[Byte] = {
    MessageDigest.getInstance("SHA-256").digest(cert.getEncoded)
  }

  private def pinnedTrustManager(expectedSha256: Array[Byte], logger: Logger): X509ExtendedTrustManager = {
    new X509ExtendedTrustManager {
      private def verify(chain: Array[X509Certificate]): Unit = {
        if (chain == null || chain.isEmpty) {
          throw new CertificateException("Empty EdgeRouter TLS server certificate chain")
        }
        val actual = certificateSha256(chain(0))
        if (!MessageDigest.isEqual(actual, expectedSha256)) {
          logger.severe(s"EdgeRouter TLS certificate SHA-256 mismatch (observed ${EdgeRouterConfig.formatSha256(actual)})")
          throw new CertificateException("EdgeRouter TLS certificate SHA-256 fingerprint mismatch")
        }
      }

      override def getAcceptedIssuers(): Array[X509Certificate] = Array.empty
      override def checkClientTrusted(chain: Array[X509Certificate], authType: String): Unit = {
        throw new CertificateException("Client certificates are not supported")
      }
      override def checkClientTrusted(chain: Array[X509Certificate], authType: String, socket: Socket): Unit = {
        throw new CertificateException("Client certificates are not supported")
      }
      override def checkClientTrusted(chain: Array[X509Certificate], authType: String, engine: SSLEngine): Unit = {
        throw new CertificateException("Client certificates are not supported")
      }
      override def checkServerTrusted(chain: Array[X509Certificate], authType: String): Unit = verify(chain)
      override def checkServerTrusted(chain: Array[X509Certificate], authType: String, socket: Socket): Unit = verify(chain)
      override def checkServerTrusted(chain: Array[X509Certificate], authType: String, engine: SSLEngine): Unit = verify(chain)
    }
  }

  private def insecureTrustManager(): X509ExtendedTrustManager = {
    new X509ExtendedTrustManager {
      override def getAcceptedIssuers(): Array[X509Certificate] = Array.empty
      override def checkClientTrusted(chain: Array[X509Certificate], authType: String): Unit = {
        throw new CertificateException("Client certificates are not supported")
      }
      override def checkClientTrusted(chain: Array[X509Certificate], authType: String, socket: Socket): Unit = {
        throw new CertificateException("Client certificates are not supported")
      }
      override def checkClientTrusted(chain: Array[X509Certificate], authType: String, engine: SSLEngine): Unit = {
        throw new CertificateException("Client certificates are not supported")
      }
      override def checkServerTrusted(chain: Array[X509Certificate], authType: String): Unit = ()
      override def checkServerTrusted(chain: Array[X509Certificate], authType: String, socket: Socket): Unit = ()
      override def checkServerTrusted(chain: Array[X509Certificate], authType: String, engine: SSLEngine): Unit = ()
    }
  }

  def buildSslContext(tlsMode: EdgeRouterTlsMode, logger: Logger): Try[SSLContext] = {
    tlsMode match {
      case EdgeRouterTlsMode.SystemCa =>
        Try(SSLContext.getDefault)
      case EdgeRouterTlsMode.PinnedSha256(expected) =>
        Try {
          val ctx = SSLContext.getInstance("TLS")
          ctx.init(null, Array[TrustManager](pinnedTrustManager(expected, logger)), null)
          ctx
        }
      case EdgeRouterTlsMode.Insecure =>
        Try {
          val ctx = SSLContext.getInstance("TLS")
          ctx.init(null, Array[TrustManager](insecureTrustManager()), null)
          ctx
        }
    }
  }
}

final class EdgeRouterFrameDecoder(maxBufferBytes: Int = EdgeRouterFrameDecoder.DefaultMaxBufferBytes) {
  private var buf: Array[Byte] = new Array[Byte](Math.min(EdgeRouterFrameDecoder.InitialCapacity, maxBufferBytes))
  private var len: Int = 0
  private var overflowed: Boolean = false

  def hasOverflowed: Boolean = overflowed

  def append(chunk: CharSequence): Boolean = {
    if (overflowed) {
      false
    } else {
      val bytes = chunk.toString.getBytes(StandardCharsets.UTF_8)
      if (bytes.length > maxBufferBytes - len) {
        overflowed = true
        false
      } else {
        ensureCapacity(len + bytes.length)
        java.lang.System.arraycopy(bytes, 0, buf, len, bytes.length)
        len += bytes.length
        true
      }
    }
  }

  def drainFrames(onFrame: (Array[Byte], Int, Int) => Boolean): Unit = {
    var keepGoing = true
    while (keepGoing && !overflowed) {
      var pos = 0
      while (pos < len && isFrameWhitespace(buf(pos))) {
        pos += 1
      }
      if (pos > 0) {
        compactFrom(pos)
      }
      if (len == 0) {
        keepGoing = false
      } else {
        var nlIdx = -1
        var i = 0
        val headerLimit = Math.min(len, EdgeRouterFrameDecoder.MaxHeaderBytes)
        while (i < headerLimit && nlIdx < 0) {
          if (buf(i) == '\n'.toByte) {
            nlIdx = i
          }
          i += 1
        }
        if (nlIdx < 0) {
          if (len >= EdgeRouterFrameDecoder.MaxHeaderBytes) {
            overflowed = true
          }
          keepGoing = false
        } else {
          parseFrameLength(buf, 0, nlIdx) match {
            case Some(frameLen) if frameLen >= 0 && frameLen <= maxBufferBytes =>
              val payloadStart = nlIdx + 1
              val payloadEnd = payloadStart + frameLen
              if (len < payloadEnd) {
                keepGoing = false
              } else {
                val shouldContinue =
                  if (frameLen == 0) true
                  else onFrame(buf, payloadStart, payloadEnd)
                compactFrom(payloadEnd)
                keepGoing = shouldContinue
              }
            case _ =>
              overflowed = true
              keepGoing = false
          }
        }
      }
    }
  }

  private def ensureCapacity(required: Int): Unit = {
    if (required > buf.length) {
      var newCap = Math.max(buf.length, 256)
      while (newCap < required) {
        newCap = Math.min(maxBufferBytes, newCap * 2)
      }
      val resized = new Array[Byte](newCap)
      java.lang.System.arraycopy(buf, 0, resized, 0, len)
      buf = resized
    }
  }

  private def compactFrom(offset: Int): Unit = {
    val remaining = len - offset
    if (remaining > 0) {
      java.lang.System.arraycopy(buf, offset, buf, 0, remaining)
      len = remaining
    } else {
      len = 0
    }
  }

  private def isFrameWhitespace(b: Byte): Boolean = {
    b == ' '.toByte || b == '\r'.toByte || b == '\n'.toByte || b == '\t'.toByte
  }

  private def parseFrameLength(bytes: Array[Byte], start: Int, end: Int): Option[Int] = {
    var s = start
    var e = end
    while (e > s && bytes(e - 1) == '\r'.toByte) {
      e -= 1
    }
    if (s >= e) {
      None
    } else {
      var value = 0
      var valid = true
      while (s < e && valid) {
        val c = bytes(s)
        if (c >= '0'.toByte && c <= '9'.toByte) {
          val digit = c - '0'.toByte
          if (value > (Int.MaxValue - digit) / 10) {
            valid = false
          } else {
            value = value * 10 + digit
          }
        } else {
          valid = false
        }
        s += 1
      }
      if (valid) Some(value) else None
    }
  }
}

object EdgeRouterFrameDecoder {
  final val InitialCapacity: Int = 4096
  final val DefaultMaxBufferBytes: Int = 65536
  final val MaxHeaderBytes: Int = 16
}

enum EdgeFrameResult {
  case NotInterfaces
  case InterfacesChecked(address: Option[InetAddress])
}

object EdgeRouterJson {
  val EmbeddedReaderConfig: ReaderConfig =
    ReaderConfig
      .withPreferredBufSize(512)
      .withPreferredCharBufSize(64)
      .withMaxBufSize(EdgeRouterFrameDecoder.DefaultMaxBufferBytes)
      .withMaxCharBufSize(4096)

  def isUsableIpv4(addr: Inet4Address): Boolean = {
    val bytes = addr.getAddress
    val b0 = bytes(0) & 0xff
    val b1 = bytes(1) & 0xff
    val b2 = bytes(2) & 0xff
    val b3 = bytes(3) & 0xff
    val isBroadcast = b0 == 255 && b1 == 255 && b2 == 255 && b3 == 255
    !addr.isAnyLocalAddress &&
      !addr.isLoopbackAddress &&
      !addr.isLinkLocalAddress &&
      !addr.isMulticastAddress &&
      b0 != 0 &&
      !isBroadcast
  }

  def isCgnat(addr: Inet4Address): Boolean = {
    val bytes = addr.getAddress
    (bytes(0) & 0xff) == 100 && (bytes(1) & 0xc0) == 64
  }

  def isPublicIpv4(addr: Inet4Address): Boolean = {
    isUsableIpv4(addr) && !addr.isSiteLocalAddress && !isCgnat(addr)
  }

  def parseIpv4Literal(cidr: String): Option[Inet4Address] = {
    val trimmed = cidr.trim
    val slashIdx = trimmed.indexOf('/')
    val ipPart = if (slashIdx >= 0) trimmed.substring(0, slashIdx).trim else trimmed
    if (ipPart.isEmpty || ipPart.indexOf(':') >= 0) {
      None
    } else {
      var validChars = true
      var i = 0
      while (i < ipPart.length && validChars) {
        val c = ipPart.charAt(i)
        if ((c < '0' || c > '9') && c != '.') {
          validChars = false
        }
        i += 1
      }
      if (!validChars) {
        None
      } else {
        Try(InetAddress.ofLiteral(ipPart)).toOption.collect {
          case ipv4: Inet4Address => ipv4
        }
      }
    }
  }

  def decodeFrame(
      buf: Array[Byte]
    , from: Int
    , to: Int
    , wanInterface: String
    , allowPrivateIp: Boolean
  ): EdgeFrameResult = {
    val codec = frameCodec(wanInterface, allowPrivateIp)
    Try(readFromSubArray(buf, from, to, EmbeddedReaderConfig)(using codec))
      .getOrElse(EdgeFrameResult.NotInterfaces)
  }

  def extractWanIpv4(json: String, wanInterface: String, allowPrivateIp: Boolean = false): Option[InetAddress] = {
    val bytes = json.getBytes(StandardCharsets.UTF_8)
    decodeFrame(bytes, 0, bytes.length, wanInterface, allowPrivateIp) match {
      case EdgeFrameResult.InterfacesChecked(addr) => addr
      case EdgeFrameResult.NotInterfaces => None
    }
  }

  private def frameCodec(wanInterface: String, allowPrivateIp: Boolean): JsonValueCodec[EdgeFrameResult] = {
    new JsonValueCodec[EdgeFrameResult] {
      override def nullValue: EdgeFrameResult = EdgeFrameResult.NotInterfaces

      override def encodeValue(x: EdgeFrameResult, out: JsonWriter): Unit = out.writeNull()

      override def decodeValue(in: JsonReader, default: EdgeFrameResult): EdgeFrameResult = {
        decodeTopObject(in, wanInterface, allowPrivateIp)
      }
    }
  }

  private def decodeTopObject(in: JsonReader, wanInterface: String, allowPrivateIp: Boolean): EdgeFrameResult = {
    if (!in.isNextToken('{'.toByte)) {
      in.rollbackToken()
      in.skip()
      EdgeFrameResult.NotInterfaces
    } else if (in.isNextToken('}'.toByte)) {
      EdgeFrameResult.NotInterfaces
    } else {
      in.rollbackToken()
      var foundInterfaces = false
      var resolvedIp: Option[InetAddress] = None
      var cont = true
      while (cont) {
        val keyLen = in.readKeyAsCharBuf()
        if (in.isCharBufEqualsTo(keyLen, "interfaces")) {
          foundInterfaces = true
          val candidate = decodeInterfacesObject(in, wanInterface, allowPrivateIp)
          if (resolvedIp.isEmpty) {
            resolvedIp = candidate
          }
        } else if (in.isCharBufEqualsTo(keyLen, "output")) {
          decodeTopObject(in, wanInterface, allowPrivateIp) match {
            case EdgeFrameResult.InterfacesChecked(candidate) =>
              foundInterfaces = true
              if (resolvedIp.isEmpty) {
                resolvedIp = candidate
              }
            case EdgeFrameResult.NotInterfaces => ()
          }
        } else {
          in.skip()
        }
        val next = in.nextToken()
        if (next == ','.toByte) {
          cont = true
        } else if (next == '}'.toByte) {
          cont = false
        } else {
          in.decodeError("expected ',' or '}'")
        }
      }
      if (foundInterfaces) EdgeFrameResult.InterfacesChecked(resolvedIp) else EdgeFrameResult.NotInterfaces
    }
  }

  private def decodeInterfacesObject(in: JsonReader, wanInterface: String, allowPrivateIp: Boolean): Option[InetAddress] = {
    if (!in.isNextToken('{'.toByte)) {
      in.rollbackToken()
      in.skip()
      None
    } else if (in.isNextToken('}'.toByte)) {
      None
    } else {
      in.rollbackToken()
      var resolvedIp: Option[InetAddress] = None
      var cont = true
      while (cont) {
        val keyLen = in.readKeyAsCharBuf()
        if (resolvedIp.isEmpty && in.isCharBufEqualsTo(keyLen, wanInterface)) {
          resolvedIp = decodeInterfaceEntry(in, allowPrivateIp)
        } else {
          in.skip()
        }
        val next = in.nextToken()
        if (next == ','.toByte) {
          cont = true
        } else if (next == '}'.toByte) {
          cont = false
        } else {
          in.decodeError("expected ',' or '}'")
        }
      }
      resolvedIp
    }
  }

  private def decodeInterfaceEntry(in: JsonReader, allowPrivateIp: Boolean): Option[InetAddress] = {
    if (!in.isNextToken('{'.toByte)) {
      in.rollbackToken()
      in.skip()
      None
    } else if (in.isNextToken('}'.toByte)) {
      None
    } else {
      in.rollbackToken()
      var publicIp: Option[InetAddress] = None
      var fallbackPrivateIp: Option[InetAddress] = None
      var cont = true
      while (cont) {
        val keyLen = in.readKeyAsCharBuf()
        val isAddrKey =
          in.isCharBufEqualsTo(keyLen, "addresses") ||
            in.isCharBufEqualsTo(keyLen, "ipv4") ||
            in.isCharBufEqualsTo(keyLen, "inet") ||
            in.isCharBufEqualsTo(keyLen, "ip")
        if (isAddrKey) {
          val (pub, priv) = decodeAddressArray(in, allowPrivateIp)
          if (publicIp.isEmpty) {
            publicIp = pub
          }
          if (fallbackPrivateIp.isEmpty) {
            fallbackPrivateIp = priv
          }
        } else {
          in.skip()
        }
        val next = in.nextToken()
        if (next == ','.toByte) {
          cont = true
        } else if (next == '}'.toByte) {
          cont = false
        } else {
          in.decodeError("expected ',' or '}'")
        }
      }
      publicIp.orElse(if (allowPrivateIp) fallbackPrivateIp else None)
    }
  }

  private def decodeAddressArray(in: JsonReader, allowPrivateIp: Boolean): (Option[InetAddress], Option[InetAddress]) = {
    if (!in.isNextToken('['.toByte)) {
      in.rollbackToken()
      in.skip()
      (None, None)
    } else if (in.isNextToken(']'.toByte)) {
      (None, None)
    } else {
      in.rollbackToken()
      var publicIp: Option[InetAddress] = None
      var privateIp: Option[InetAddress] = None
      var cont = true
      while (cont) {
        if (in.isNextToken('"'.toByte)) {
          in.rollbackToken()
          val raw = in.readString(null)
          if (raw != null && publicIp.isEmpty) {
            parseIpv4Literal(raw).foreach { ipv4 =>
              if (isPublicIpv4(ipv4)) {
                publicIp = Some(ipv4)
              } else if (allowPrivateIp && privateIp.isEmpty && isUsableIpv4(ipv4)) {
                privateIp = Some(ipv4)
              }
            }
          }
        } else {
          in.rollbackToken()
          in.skip()
        }
        val next = in.nextToken()
        if (next == ','.toByte) {
          cont = true
        } else if (next == ']'.toByte) {
          cont = false
        } else {
          in.decodeError("expected ',' or ']'")
        }
      }
      (publicIp, privateIp)
    }
  }
}

final case class EdgeSession(cookieHeader: String, sessionId: String) {
  override def toString(): String = "EdgeSession(<redacted>)"
}

object EdgeRouterExternalIPProvider extends app.ScantLogging {
  private final val ConnectTimeout: Duration = Duration.ofSeconds(3)
  private final val RequestTimeout: Duration = Duration.ofSeconds(5)
  private final val WebSocketTimeoutSeconds: Long = 5L

  def extractSessionFromCookies(setCookieHeaders: Seq[String]): Option[EdgeSession] = {
    val ordered = scala.collection.mutable.LinkedHashMap.empty[String, String]
    setCookieHeaders.foreach { header =>
      val semiIdx = header.indexOf(';')
      val pair = if (semiIdx >= 0) header.substring(0, semiIdx) else header
      val eqIdx = pair.indexOf('=')
      if (eqIdx > 0) {
        val name = pair.substring(0, eqIdx).trim
        val value = pair.substring(eqIdx + 1).trim
        if (name.nonEmpty && value.nonEmpty) {
          val _ = ordered.put(name, value)
        }
      }
    }
    val sessionIdOpt = ordered.get("PHPSESSID").orElse(ordered.get("beaker.session.id"))
    sessionIdOpt.map { sessionId =>
      val cookieHeader = ordered.iterator.map { case (k, v) => s"$k=$v" }.mkString("; ")
      EdgeSession(cookieHeader = cookieHeader, sessionId = sessionId)
    }
  }

  def buildSubscribeFrame(sessionId: String): String = {
    val escaped = sessionId.replace("\\", "\\\\").replace("\"", "\\\"")
    val payload = s"""{"SUBSCRIBE":[{"name":"interfaces"}],"UNSUBSCRIBE":[],"SESSION_ID":"$escaped"}"""
    val byteLen = payload.getBytes(StandardCharsets.UTF_8).length
    s"$byteLen\n$payload"
  }
}

case class EdgeRouterExternalIPProvider(
    configSource: () => Properties = () => app.Scant.configuration()
) extends ExternalIPProvider with app.ScantLogging {
  import EdgeRouterExternalIPProvider._

  private val sessionRef = new AtomicReference[Option[EdgeSession]](None)

  private lazy val clientState: Option[(EdgeRouterConfig, HttpClient)] = {
    EdgeRouterConfig.fromProperties(configSource()) match {
      case Left(err) =>
        logger.severe(s"Invalid EdgeRouter configuration: $err")
        None
      case Right(cfg) =>
        if (cfg.tlsMode == EdgeRouterTlsMode.Insecure) {
          logger.warning(s"EdgeRouter TLS certificate verification disabled for ${cfg.hostHeader} (router.tls.insecure=true); configure router.tls.sha256 to pin the certificate")
        }
        EdgeRouterTls.buildSslContext(cfg.tlsMode, logger) match {
          case Success(sslCtx) =>
            val client = HttpClient
              .newBuilder()
              .version(HttpClient.Version.HTTP_1_1)
              .followRedirects(HttpClient.Redirect.NEVER)
              .connectTimeout(ConnectTimeout)
              .sslContext(sslCtx)
              .executor(concurrent.BlockingExecutionContext.executor)
              .build()
            logger.info(s"CREATED EdgeRouter provider for ${cfg.hostHeader} (wan=${cfg.wanInterface})")
            Some((cfg, client))
          case Failure(ex) =>
            logger.severe(s"Unable to initialize EdgeRouter TLS context: ${ex.getMessage}")
            None
        }
    }
  }

  private[protocol] def clearCachedSession(): Unit = {
    sessionRef.set(None)
  }

  override def address(): Option[InetAddress] = {
    clientState.flatMap { case (cfg, client) =>
      val cachedOpt = sessionRef.get()
      val (sessionOpt, usedCached) = cachedOpt match {
        case some @ Some(_) => (some, true)
        case None =>
          val fresh = authenticate(cfg, client)
          if (fresh.isDefined) {
            sessionRef.set(fresh)
          }
          (fresh, false)
      }

      sessionOpt.flatMap { session =>
        queryInterfacesViaWebSocket(cfg, client, session) match {
          case Right(ipOpt) =>
            ipOpt.foreach(ip => logger.info(s"EdgeRouter WAN (${cfg.wanInterface}) address => ${ip.getHostAddress}"))
            ipOpt
          case Left(retryAuth) if retryAuth && usedCached =>
            logger.info("EdgeRouter session expired or rejected; re-authenticating")
            val _ = sessionRef.compareAndSet(Some(session), None)
            authenticate(cfg, client).flatMap { refreshed =>
              sessionRef.set(Some(refreshed))
              queryInterfacesViaWebSocket(cfg, client, refreshed) match {
                case Right(ipOpt) =>
                  ipOpt.foreach(ip => logger.info(s"EdgeRouter WAN (${cfg.wanInterface}) address => ${ip.getHostAddress}"))
                  ipOpt
                case Left(_) =>
                  None
              }
            }
          case Left(_) =>
            if (usedCached) {
              val _ = sessionRef.compareAndSet(Some(session), None)
            }
            None
        }
      }
    }
  }

  private def authenticate(cfg: EdgeRouterConfig, client: HttpClient): Option[EdgeSession] = {
    val formBody =
      s"username=${URLEncoder.encode(cfg.username, StandardCharsets.UTF_8)}&password=${URLEncoder.encode(cfg.password, StandardCharsets.UTF_8)}"
    val request = HttpRequest
      .newBuilder(cfg.loginUri)
      .timeout(RequestTimeout)
      .header("Content-Type", "application/x-www-form-urlencoded")
      .POST(HttpRequest.BodyPublishers.ofString(formBody, StandardCharsets.UTF_8))
      .build()

    Try(client.send(request, HttpResponse.BodyHandlers.discarding())) match {
      case Success(response) =>
        val status = response.statusCode()
        if (status == 303 || status == 302) {
          val cookies = response.headers().allValues("Set-Cookie").asScala.toSeq
          val sessionOpt = extractSessionFromCookies(cookies)
          if (sessionOpt.isEmpty) {
            logger.severe(s"EdgeRouter login to ${cfg.hostHeader} succeeded with HTTP $status but returned no session cookie")
          }
          sessionOpt
        } else {
          logger.severe(s"EdgeRouter login to ${cfg.hostHeader} failed with HTTP $status")
          None
        }
      case Failure(ex) =>
        logger.severe(s"EdgeRouter login to ${cfg.hostHeader} failed: ${ex.getMessage}")
        None
    }
  }

  private def queryInterfacesViaWebSocket(
      cfg: EdgeRouterConfig
    , client: HttpClient
    , session: EdgeSession
  ): Either[Boolean, Option[InetAddress]] = {
    val resultFuture = new CompletableFuture[Either[Boolean, Option[InetAddress]]]()
    val decoder = new EdgeRouterFrameDecoder()

    val listener = new WebSocket.Listener {
      override def onOpen(webSocket: WebSocket): Unit = {
        webSocket.request(1)
      }

      override def onText(webSocket: WebSocket, data: CharSequence, last: Boolean): CompletionStage[?] = {
        if (!resultFuture.isDone) {
          decoder.synchronized {
            if (!decoder.append(data)) {
              logger.warning("EdgeRouter /ws/stats buffer limit exceeded; aborting frame read")
              val _ = resultFuture.complete(Right(None))
            } else {
              decoder.drainFrames { (buf, from, to) =>
                EdgeRouterJson.decodeFrame(buf, from, to, cfg.wanInterface, cfg.allowPrivateIp) match {
                  case EdgeFrameResult.InterfacesChecked(ipOpt) =>
                    val _ = resultFuture.complete(Right(ipOpt))
                    false
                  case EdgeFrameResult.NotInterfaces =>
                    true
                }
              }
              if (decoder.hasOverflowed && !resultFuture.isDone) {
                logger.warning("EdgeRouter /ws/stats malformed or oversized frame header")
                val _ = resultFuture.complete(Right(None))
              }
            }
          }
        }
        if (!resultFuture.isDone) {
          webSocket.request(1)
        }
        null
      }

      override def onClose(webSocket: WebSocket, statusCode: Int, reason: String): CompletionStage[?] = {
        if (!resultFuture.isDone) {
          logger.fine(s"EdgeRouter /ws/stats closed before interfaces frame (status=$statusCode)")
          val _ = resultFuture.complete(Left(true))
        }
        null
      }

      override def onError(webSocket: WebSocket, error: Throwable): Unit = {
        if (!resultFuture.isDone) {
          logger.warning(s"EdgeRouter /ws/stats error: ${error.getMessage}")
          val _ = resultFuture.complete(Left(true))
        }
      }
    }

    val baseBuilder = client
      .newWebSocketBuilder()
      .connectTimeout(ConnectTimeout)
      .header("Cookie", session.cookieHeader)

    val wsBuilder = Try(baseBuilder.header("Origin", cfg.originHeader)).getOrElse(baseBuilder)

    Try(wsBuilder.buildAsync(cfg.statsWebSocketUri, listener).get(WebSocketTimeoutSeconds, TimeUnit.SECONDS)) match {
      case Failure(ex) =>
        logger.warning(s"EdgeRouter /ws/stats connect failed: ${ex.getMessage}")
        Left(true)
      case Success(ws) =>
        try {
          val subscribeMsg = buildSubscribeFrame(session.sessionId)
          val _ = ws.sendText(subscribeMsg, true).get(WebSocketTimeoutSeconds, TimeUnit.SECONDS)
          resultFuture.get(WebSocketTimeoutSeconds, TimeUnit.SECONDS)
        } catch {
          case ex: Exception =>
            logger.warning(s"EdgeRouter /ws/stats query failed: ${ex.getMessage}")
            Left(false)
        } finally {
          val _ = Try(ws.sendClose(WebSocket.NORMAL_CLOSURE, ""))
          val _ = Try(ws.abort())
        }
    }
  }

  override def toString(): String = "Ubiquiti EdgeRouter External IP provider"
}
